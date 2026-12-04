package app.loan.service;

import app.global.exception.InvalidRequestException;
import app.audit.entity.AuditAction;
import app.audit.entity.AuditEntityType;
import app.audit.service.AuditService;
import app.book.entity.Book;
import app.book.entity.BookCopyStatus;
import app.book.exception.BookNotFoundException;
import app.book.repository.BookRepository;
import app.loan.dto.BorrowerSummaryDTO;
import app.loan.dto.LoanResponseDTO;
import app.loan.dto.WeeklyLoanActivityDTO;
import app.loan.dto.TopTitleDTO;
import app.loan.entity.FineSettlement;
import app.loan.entity.Loan;
import app.loan.entity.LoanStatus;
import app.loan.exception.LoanConflictException;
import app.loan.exception.LoanNotFoundException;
import app.loan.mapper.LoanMapper;
import app.loan.repository.LoanRepository;
import app.loan.repository.projection.WeeklyLoanActivityProjection;
import app.user.entity.User;
import app.user.entity.enums.UserRole;
import app.user.exception.UserNotFoundException;
import app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.DayOfWeek;
import java.time.temporal.TemporalAdjusters;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.List;
import java.util.Set;

/**
 * Coordinates checkout, return, lost-copy resolution, fines, and role-scoped history.
 */
@Service
@RequiredArgsConstructor
public class LoanService {

    private static final int MAX_ACTIVE_LOANS = 3;
    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> SORTABLE_FIELDS =
            Set.of("id", "borrowedAt", "dueAt", "returnedAt", "status");

    private final LoanRepository loanRepository;
    private final UserRepository userRepository;
    private final BookRepository bookRepository;
    private final LoanMapper loanMapper;
    private final Clock libraryClock;
    /** Assesses the fine frozen on a loan when it closes and the live fine on overdue loans. */
    private final FinePolicy finePolicy;
    /** Records loan loss resolutions in the caller's transaction; a required collaborator, never optional. */
    private final AuditService audit;

    /** Returns a zero-filled sequence of Manila calendar weeks for authorized staff. */
    @Transactional(readOnly = true)
    public List<WeeklyLoanActivityDTO> activity(String callerId, int weeks) {
        if (weeks < 1 || weeks > 52) {
            throw new InvalidRequestException("weeks must be between 1 and 52");
        }
        boolean librarian = requireStaffRole(callerId) == UserRole.LIBRARIAN;
        LocalDate lastMonday = LocalDate.now(libraryClock).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate firstMonday = lastMonday.minusWeeks(weeks - 1L);
        List<WeeklyLoanActivityProjection> rows = loanRepository.weeklyActivity(firstMonday.atStartOfDay(),
                lastMonday.plusWeeks(1).atStartOfDay(), librarian);
        Map<LocalDate, WeeklyLoanActivityProjection> byWeek = rows.stream().collect(Collectors.toMap(
                WeeklyLoanActivityProjection::getWeekStart, row -> row));
        // The database returns only active buckets; the dashboard needs explicit zero weeks.
        return java.util.stream.IntStream.range(0, weeks).mapToObj(i -> {
            LocalDate week = firstMonday.plusWeeks(i);
            WeeklyLoanActivityProjection row = byWeek.get(week);
            return new WeeklyLoanActivityDTO(week, row == null ? 0 : row.getCheckouts(),
                    row == null ? 0 : row.getReturns());
        }).toList();
    }

    /** Counts checkouts in a bounded rolling Manila-time window for authorized staff. */
    @Transactional(readOnly = true)
    public List<TopTitleDTO> topTitles(String callerId, int days, int limit) {
        if (days < 1 || days > 365 || limit < 1 || limit > 10) {
            throw new InvalidRequestException("days must be 1-365 and limit must be 1-10");
        }
        boolean librarian = requireStaffRole(callerId) == UserRole.LIBRARIAN;
        LocalDateTime end = LocalDateTime.now(libraryClock);
        return loanRepository.topTitles(end.minusDays(days), end, librarian, limit).stream()
                .map(row -> new TopTitleDTO(row.getTitle(), row.getAuthor(), row.getCheckouts()))
                .toList();
    }

    /**
     * Requires the caller's stored role to be library staff and returns that role.
     *
     * <p>The role is read from the database rather than the token, so a demoted account loses aggregate access
     * immediately. Callers use the returned role to choose the borrower scope.</p>
     *
     * @param callerId university ID of the authenticated caller
     * @return {@link UserRole#ADMINISTRATOR} or {@link UserRole#LIBRARIAN}
     * @throws UserNotFoundException if the caller's account no longer exists
     * @throws AccessDeniedException if the caller is not library staff
     */
    private UserRole requireStaffRole(String callerId) {
        UserRole role = userRepository.findByUniversityId(callerId)
                .orElseThrow(() -> new UserNotFoundException("User not found"))
                .getUserRole();
        if (role != UserRole.ADMINISTRATOR && role != UserRole.LIBRARIAN) {
            throw new AccessDeniedException("Only library staff may list loans");
        }
        return role;
    }

    /** Shared borrower-role scope for staff lists and aggregate reports. */
    private List<UserRole> visibleLoanRoles(UserRole staffRole) {
        return switch (staffRole) {
            case ADMINISTRATOR -> List.of(UserRole.STUDENT, UserRole.FACULTY);
            case LIBRARIAN -> List.of(UserRole.STUDENT, UserRole.FACULTY, UserRole.ADMINISTRATOR);
            default -> throw new AccessDeniedException("Only library staff may list loans");
        };
    }

    /**
     * Borrows an available physical copy for the authenticated student or faculty member.
     *
     * @param callerUniversityId university ID from the authenticated principal
     * @param bookId physical copy identifier
     * @return the newly created loan response
     * @throws UserNotFoundException if the authenticated account no longer exists
     * @throws BookNotFoundException if the physical copy does not exist
     * @throws AccessDeniedException if the caller is not a student or faculty member
     * @throws LoanConflictException if the caller is overdue, at the loan limit, or the copy is unavailable
     */
    @Transactional
    public LoanResponseDTO borrow(String callerUniversityId, Long bookId) {
        // Lock the borrower so simultaneous checkouts cannot both pass the three-loan limit.
        User borrower = userRepository.findByUniversityIdForUpdate(callerUniversityId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));

        // Only student patrons and faculty patrons may create new loans.
        if (borrower.getUserRole() != UserRole.STUDENT && borrower.getUserRole() != UserRole.FACULTY) {
            throw new AccessDeniedException("Only students and faculty may borrow books");
        }

        // Lock the copy so two different borrowers cannot pass the availability check together.
        Book book = bookRepository.findByIdForUpdate(bookId)
                .orElseThrow(() -> new BookNotFoundException("Book not found: " + bookId));

        // A lost physical item remains in history and must never be loaned again.
        if (book.getCopyStatus() == BookCopyStatus.LOST
                || loanRepository.existsByBook_IdAndStatus(bookId, LoanStatus.LOST)) {
            throw new LoanConflictException("Book copy has been marked lost", "LOAN_COPY_UNAVAILABLE");
        }

        // The partial unique index remains the final guard for one active loan per copy.
        if (loanRepository.existsByBook_IdAndStatus(bookId, LoanStatus.ACTIVE)) {
            throw new LoanConflictException("Book copy is already borrowed", "LOAN_COPY_UNAVAILABLE");
        }

        // Use one clock reading for the overdue check and the loan's checkout timestamp.
        LocalDateTime borrowedAt = LocalDateTime.now(libraryClock);
        if (loanRepository.existsByBorrower_UniversityIdAndStatusAndDueAtBefore(
                callerUniversityId, LoanStatus.ACTIVE, borrowedAt)) {
            throw new LoanConflictException("Return overdue loans before borrowing again", "LOAN_BORROWER_OVERDUE");
        }

        // Returned and lost loans remain historical but do not count toward the active limit.
        long activeLoanCount = loanRepository.countByBorrower_UniversityIdAndStatus(
                callerUniversityId, LoanStatus.ACTIVE);
        if (activeLoanCount >= MAX_ACTIVE_LOANS) {
            throw new LoanConflictException("A borrower may have at most three active loans", "LOAN_LIMIT_REACHED");
        }

        // The agreed loan period is 14 calendar days with no weekend or holiday extension.
        Loan loan = new Loan(borrower, book, borrowedAt, borrowedAt.plusDays(14));
        Loan savedLoan = loanRepository.saveAndFlush(loan);

        // Map lazy relations before the transaction closes.
        return loanMapper.toResponse(savedLoan, borrowedAt);
    }

    /**
     * Returns an active loan owned by the authenticated borrower.
     *
     * @param callerUniversityId university ID from the authenticated principal
     * @param loanId loan identifier
     * @return the updated loan response
     * @throws LoanNotFoundException if the loan is missing or belongs to another borrower
     * @throws LoanConflictException if the loan has already been returned or marked lost
     */
    @Transactional
    public LoanResponseDTO returnLoan(String callerUniversityId, Long loanId) {
        // Lock the loan so concurrent return or lost actions cannot both change its state.
        Loan loan = loanRepository.findByIdForUpdate(loanId)
                .orElseThrow(() -> new LoanNotFoundException("Loan not found"));

        // Use the same not-found response for unknown and another person's loan IDs.
        if (!loan.getBorrower().getUniversityId().equals(callerUniversityId)) {
            throw new LoanNotFoundException("Loan not found");
        }

        // A returned or lost loan is terminal and cannot be returned a second time.
        if (!loan.isActive()) {
            throw new LoanConflictException("Loan is no longer active", "LOAN_NOT_ACTIVE");
        }

        // Record the actual return time and freeze the overdue fine; the entity moves from ACTIVE to RETURNED.
        LocalDateTime returnedAt = LocalDateTime.now(libraryClock);
        loan.markReturned(returnedAt, finePolicy.assessReturn(loan, returnedAt));

        // Dirty checking persists the state transition when the transaction commits.
        return loanMapper.toResponse(loan, returnedAt);
    }

    /**
     * Marks an active loan and its physical copy as lost for authorized library staff.
     *
     * @param callerUniversityId university ID from the authenticated staff principal
     * @param loanId loan identifier to resolve
     * @return the lost loan response with staff audit data
     * @throws UserNotFoundException if the authenticated staff account no longer exists
     * @throws LoanNotFoundException if the loan does not exist
     * @throws AccessDeniedException if the caller or target patron is outside the staff scope
     * @throws LoanConflictException if the loan is no longer active
     */
    @Transactional
    public LoanResponseDTO markLost(String callerUniversityId, Long loanId) {
        // Read the staff role from the persisted account, not from a client-supplied field.
        User staff = userRepository.findByUniversityId(callerUniversityId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));

        // Assistants and librarians can resolve lost loans; patrons cannot.
        if (staff.getUserRole() != UserRole.ADMINISTRATOR && staff.getUserRole() != UserRole.LIBRARIAN) {
            throw new AccessDeniedException("Only library assistants and librarians may mark loans lost");
        }

        // Lock the event so return and loss cannot both win the terminal transition.
        Loan loan = loanRepository.findByIdForUpdate(loanId)
                .orElseThrow(() -> new LoanNotFoundException("Loan not found"));

        // Apply the same target-role visibility boundary used for staff loan histories.
        if (!canManageLoanBorrower(staff.getUserRole(), loan.getBorrower().getUserRole())) {
            throw new AccessDeniedException("You are not allowed to resolve this patron's loan");
        }

        // Only active loans can be resolved as lost.
        if (!loan.isActive()) {
            throw new LoanConflictException("Only active loans can be marked lost", "LOAN_NOT_ACTIVE");
        }

        // Lock and update the copy in the same transaction so lost inventory cannot be re-loaned.
        Book book = bookRepository.findByIdForUpdate(loan.getBook().getId())
                .orElseThrow(() -> new BookNotFoundException("Book not found: " + loan.getBook().getId()));
        LocalDateTime lostAt = LocalDateTime.now(libraryClock);
        // Freeze the overdue fine up to now plus the replacement charge with the loss.
        loan.markLost(staff, lostAt, finePolicy.assessLoss(loan, lostAt));
        book.markLost();
        audit.record(AuditAction.LOAN_MARKED_LOST, AuditEntityType.LOAN, loanId.toString(), null);

        // The lost loan remains in history and is no longer overdue or active.
        return loanMapper.toResponse(loan, lostAt);
    }

    /**
     * Records that a closed loan's whole fine was paid or waived, for authorized library staff.
     *
     * @param callerUniversityId university ID from the authenticated staff principal
     * @param loanId loan whose fine is settled
     * @param settlement whether the borrower paid or staff waived the fine
     * @return the loan with its settled fine
     * @throws UserNotFoundException if the authenticated staff account no longer exists
     * @throws LoanNotFoundException if the loan does not exist
     * @throws AccessDeniedException if the caller or the loan's borrower is outside the staff scope
     * @throws LoanConflictException if the loan has no fine to settle or it is already settled
     */
    @Transactional
    public LoanResponseDTO settleFine(String callerUniversityId, Long loanId, FineSettlement settlement) {
        // Read the staff role from the persisted account so a demoted account loses access at once.
        User staff = userRepository.findByUniversityId(callerUniversityId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));
        if (staff.getUserRole() != UserRole.ADMINISTRATOR && staff.getUserRole() != UserRole.LIBRARIAN) {
            throw new AccessDeniedException("Only library assistants and librarians may settle fines");
        }

        // Lock the loan so two staff members cannot both settle the same fine.
        Loan loan = loanRepository.findByIdForUpdate(loanId)
                .orElseThrow(() -> new LoanNotFoundException("Loan not found"));

        // Settling uses the same borrower-role scope as resolving a loss.
        if (!canManageLoanBorrower(staff.getUserRole(), loan.getBorrower().getUserRole())) {
            throw new AccessDeniedException("You are not allowed to settle this patron's fine");
        }

        // The entity rejects active loans, zero fines, and repeat settlements.
        LocalDateTime settledAt = LocalDateTime.now(libraryClock);
        loan.settleFine(staff, settlement, settledAt);
        audit.record(AuditAction.LOAN_FINE_SETTLED, AuditEntityType.LOAN, loanId.toString(), null);
        return loanMapper.toResponse(loan, settledAt);
    }

    /**
     * Returns the authenticated borrower's dashboard totals.
     *
     * <p>The balance adds the unsettled fines frozen on closed loans to the fines still accruing on overdue active
     * loans, so it matches the sum of the unsettled fines shown in the borrower's history.</p>
     *
     * <p>The totals come from several queries, so they run at REPEATABLE READ: on PostgreSQL every query in the
     * transaction then reads one snapshot. At the default READ COMMITTED, a return committing between the overdue
     * query and the frozen-fine sum would count that loan's fine twice, once live and once frozen. A read-only
     * transaction cannot hit a serialization failure, so this needs no retry.</p>
     *
     * @param callerUniversityId university ID from the authenticated principal
     * @return lifetime, active, and overdue counts and the PHP balance
     * @throws UserNotFoundException if the authenticated account no longer exists
     * @throws AccessDeniedException if the caller is not a student or faculty borrower
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public BorrowerSummaryDTO getBorrowerSummary(String callerUniversityId) {
        // Only borrowers have a borrowing dashboard; the route gate is repeated here from the stored role.
        User caller = userRepository.findByUniversityId(callerUniversityId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));
        if (caller.getUserRole() != UserRole.STUDENT && caller.getUserRole() != UserRole.FACULTY) {
            throw new AccessDeniedException("Only students and faculty have a borrowing summary");
        }

        // One clock reading keeps the overdue count and the live fines consistent; the transaction's snapshot keeps
        // the queries below consistent with each other.
        LocalDateTime now = LocalDateTime.now(libraryClock);
        List<Loan> overdueLoans = loanRepository.findByBorrower_UniversityIdAndStatusAndDueAtBefore(
                callerUniversityId, LoanStatus.ACTIVE, now);

        // Live fines come from the policy; frozen fines are already-assessed stored amounts.
        BigDecimal liveFines = overdueLoans.stream()
                .map(loan -> finePolicy.currentFine(loan, now))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal balance = loanRepository.sumUnsettledFrozenFines(callerUniversityId)
                .add(liveFines)
                .setScale(2, RoundingMode.HALF_UP);

        return new BorrowerSummaryDTO(
                loanRepository.countByBorrower_UniversityId(callerUniversityId),
                loanRepository.countByBorrower_UniversityIdAndStatus(callerUniversityId, LoanStatus.ACTIVE),
                overdueLoans.size(),
                balance,
                FinePolicy.CURRENCY,
                now);
    }

    /**
     * Returns the authenticated caller's loan history.
     *
     * @param callerUniversityId university ID from the authenticated principal
     * @param pageable requested page, size, and sort order
     * @return the caller's history, including active and terminal loans
     */
    @Transactional(readOnly = true)
    public Page<LoanResponseDTO> getMyHistory(String callerUniversityId, Pageable pageable) {
        // Clamp the page size and restrict client-controlled sort properties.
        Pageable safePageable = normalizePageable(pageable);
        LocalDateTime now = LocalDateTime.now(libraryClock);

        // The repository fetches relations needed by the response in the same query.
        return loanRepository.findByBorrower_UniversityId(callerUniversityId, safePageable)
                .map(loan -> loanMapper.toResponse(loan, now));
    }

    /**
     * Returns a patron's loan history when permitted by the staff role matrix.
     *
     * @param callerUniversityId university ID from the authenticated staff principal
     * @param targetUniversityId university ID of the patron whose history is requested
     * @param pageable requested page, size, and sort order
     * @return the authorized patron's history
     * @throws UserNotFoundException if caller or target account does not exist
     * @throws AccessDeniedException if the caller cannot inspect the target role
     */
    @Transactional(readOnly = true)
    public Page<LoanResponseDTO> getPatronHistory(
            String callerUniversityId,
            String targetUniversityId,
            Pageable pageable
    ) {
        // Load both roles so staff access is checked against the requested patron, not just the route.
        User staff = userRepository.findByUniversityId(callerUniversityId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));
        User patron = userRepository.findByUniversityId(targetUniversityId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));

        // Enforce assistant versus librarian history scope in the service layer.
        if (!canManageLoanBorrower(staff.getUserRole(), patron.getUserRole())) {
            throw new AccessDeniedException("You are not allowed to view this patron's loan history");
        }

        // Apply the same page bounds and ordering policy as personal history.
        Pageable safePageable = normalizePageable(pageable);
        LocalDateTime now = LocalDateTime.now(libraryClock);

        // Return only loans owned by the authorized target account.
        return loanRepository.findByBorrower_UniversityId(targetUniversityId, safePageable)
                .map(loan -> loanMapper.toResponse(loan, now));
    }

    /**
     * Lists library-wide loans within the persisted staff role's borrower scope.
     * Filters are applied in the repository query so page counts include only visible rows.
     */
    @Transactional(readOnly = true)
    public Page<LoanResponseDTO> getStaffLoans(String callerUniversityId, LoanStatus status,
                                                boolean overdue, String borrowerId, Pageable pageable) {
        User staff = userRepository.findByUniversityId(callerUniversityId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));
        List<UserRole> visibleRoles = visibleLoanRoles(staff.getUserRole());

        // An explicit borrower must exist; retain the existing staff-to-target role boundary.
        if (borrowerId != null) {
            User borrower = userRepository.findByUniversityId(borrowerId)
                    .orElseThrow(() -> new UserNotFoundException("User not found"));
            if (!canManageLoanBorrower(staff.getUserRole(), borrower.getUserRole())) {
                throw new AccessDeniedException("You are not allowed to view this patron's loans");
            }
        }

        Pageable safePageable = normalizePageable(pageable);
        LocalDateTime now = LocalDateTime.now(libraryClock);
        return loanRepository.findStaffLoans(visibleRoles, status, overdue, LoanStatus.ACTIVE,
                        now, borrowerId, safePageable)
                .map(loan -> loanMapper.toResponse(loan, now));
    }

    /**
     * Applies pagination bounds, an allowed sort-field list, and a stable ID tie-breaker.
     *
     * @param pageable Spring-bound page request
     * @return safe page request for repository use
     */
    private Pageable normalizePageable(Pageable pageable) {
        // Reject fields that do not map to safe and supported Loan properties.
        if (pageable.getSort().stream().anyMatch(order -> !SORTABLE_FIELDS.contains(order.getProperty()))) {
            throw new InvalidRequestException("Unsupported loan sort field");
        }

        // Use the documented order when the client does not request sorting.
        Sort sort = pageable.getSort().isSorted()
                ? pageable.getSort()
                : Sort.by(Sort.Direction.DESC, "borrowedAt");

        // Add the primary key so equal timestamps never make page ordering unstable.
        if (sort.getOrderFor("id") == null) {
            sort = sort.and(Sort.by(Sort.Direction.DESC, "id"));
        }

        // Enforce the API's documented maximum even if resolver configuration changes.
        int pageSize = Math.min(pageable.getPageSize(), MAX_PAGE_SIZE);
        return PageRequest.of(pageable.getPageNumber(), pageSize, sort);
    }

    /**
     * Checks whether a staff role may inspect or resolve the target patron's loans.
     *
     * @param staffRole authenticated staff role
     * @param borrowerRole role of the loan's borrower
     * @return true when the staff role has access to that borrower's history
     */
    private boolean canManageLoanBorrower(UserRole staffRole, UserRole borrowerRole) {
        // Library assistants can access student/faculty loans; librarians can also access assistant loans.
        return switch (staffRole) {
            case ADMINISTRATOR -> borrowerRole == UserRole.STUDENT || borrowerRole == UserRole.FACULTY;
            case LIBRARIAN -> borrowerRole == UserRole.STUDENT
                    || borrowerRole == UserRole.FACULTY
                    || borrowerRole == UserRole.ADMINISTRATOR;
            default -> false;
        };
    }
}
