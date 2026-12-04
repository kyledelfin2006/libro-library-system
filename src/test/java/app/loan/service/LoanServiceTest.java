package app.loan.service;

import app.audit.entity.AuditAction;
import app.audit.entity.AuditEntityType;
import app.audit.service.AuditService;
import app.book.entity.Book;
import app.book.entity.BookCopyStatus;
import app.book.repository.BookRepository;
import app.loan.dto.BorrowerSummaryDTO;
import app.loan.dto.LoanResponseDTO;
import app.loan.entity.FineSettlement;
import app.loan.entity.Loan;
import app.loan.entity.LoanOutcome;
import app.loan.entity.LoanStatus;
import app.loan.exception.LoanConflictException;
import app.loan.exception.LoanNotFoundException;
import app.loan.mapper.LoanMapper;
import app.loan.repository.LoanRepository;
import app.user.entity.User;
import app.user.entity.enums.UserRole;
import app.user.exception.UserNotFoundException;
import app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Unit tests for loan rules, ownership boundaries, state changes, and history paging. */
@ExtendWith(MockitoExtension.class)
class LoanServiceTest {

    private static final String BORROWER_ID = "2025-4321";
    private static final String STAFF_ID = "2025-8765";
    private static final Long BOOK_ID = 42L;
    private static final Long LOAN_ID = 81L;
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 19, 10, 30);
    private static final Clock LIBRARY_CLOCK = Clock.fixed(
            Instant.parse("2026-10-19T02:30:00Z"), ZoneId.of("Asia/Manila"));

    @Mock
    private LoanRepository loanRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private BookRepository bookRepository;

    @Mock
    private AuditService audit;

    private LoanService loanService;

    /** Builds the service with a real mapper and fixed library time for deterministic assertions. */
    @BeforeEach
    void setUp() {
        loanService = new LoanService(
                loanRepository, userRepository, bookRepository, new LoanMapper(TestFinePolicies.standard()), LIBRARY_CLOCK,
                TestFinePolicies.standard(), audit);
    }

    /** Verifies a student checkout creates an active 14-day loan from the authenticated identity. */
    @Test
    void borrow_createsFourteenDayActiveLoanForStudent() {
        User borrower = user(UserRole.STUDENT, BORROWER_ID);
        Book copy = book();
        stubAvailableBorrow(borrower, copy);
        when(loanRepository.saveAndFlush(any(Loan.class))).thenAnswer(invocation -> invocation.getArgument(0));

        LoanResponseDTO response = loanService.borrow(BORROWER_ID, BOOK_ID);

        assertEquals(BORROWER_ID, response.borrowerUniversityId());
        assertEquals(BOOK_ID, response.bookId());
        assertEquals(NOW, response.borrowedAt());
        assertEquals(NOW.plusDays(14), response.dueAt());
        assertEquals(LoanStatus.ACTIVE, response.status());
        assertFalse(response.overdue());
        verify(userRepository).findByUniversityIdForUpdate(BORROWER_ID);
        verify(bookRepository).findByIdForUpdate(BOOK_ID);
    }

    /** Verifies faculty can use the same patron checkout path as students. */
    @Test
    void borrow_allowsFaculty() {
        User faculty = user(UserRole.FACULTY, BORROWER_ID);
        stubAvailableBorrow(faculty, book());
        when(loanRepository.saveAndFlush(any(Loan.class))).thenAnswer(invocation -> invocation.getArgument(0));

        LoanResponseDTO response = loanService.borrow(BORROWER_ID, BOOK_ID);

        assertEquals(UserRole.FACULTY, faculty.getUserRole());
        assertEquals(LoanStatus.ACTIVE, response.status());
    }

    /** Verifies library staff cannot borrow even when a copy is available. */
    @Test
    void borrow_rejectsLibraryAssistant() {
        when(userRepository.findByUniversityIdForUpdate(STAFF_ID))
                .thenReturn(Optional.of(user(UserRole.ADMINISTRATOR, STAFF_ID)));

        assertThrows(AccessDeniedException.class, () -> loanService.borrow(STAFF_ID, BOOK_ID));

        verifyNoInteractions(bookRepository, loanRepository);
    }

    /** Verifies a copy explicitly marked lost cannot be checked out again. */
    @Test
    void borrow_rejectsLostCopy() {
        User borrower = user(UserRole.STUDENT, BORROWER_ID);
        Book copy = book();
        copy.markLost();
        stubBorrowerAndCopy(borrower, copy);

        assertEquals("LOAN_COPY_UNAVAILABLE", assertThrows(LoanConflictException.class,
                () -> loanService.borrow(BORROWER_ID, BOOK_ID)).getCode());

        verify(loanRepository, never()).saveAndFlush(any());
    }

    /** Verifies an existing active loan makes the physical copy unavailable. */
    @Test
    void borrow_rejectsAlreadyBorrowedCopy() {
        User borrower = user(UserRole.STUDENT, BORROWER_ID);
        stubBorrowerAndCopy(borrower, book());
        when(loanRepository.existsByBook_IdAndStatus(BOOK_ID, LoanStatus.LOST)).thenReturn(false);
        when(loanRepository.existsByBook_IdAndStatus(BOOK_ID, LoanStatus.ACTIVE)).thenReturn(true);

        assertEquals("LOAN_COPY_UNAVAILABLE", assertThrows(LoanConflictException.class,
                () -> loanService.borrow(BORROWER_ID, BOOK_ID)).getCode());

        verify(loanRepository, never()).saveAndFlush(any());
    }

    /** Verifies a borrower with an overdue active loan cannot start another loan. */
    @Test
    void borrow_rejectsBorrowerWithOverdueLoan() {
        User borrower = user(UserRole.STUDENT, BORROWER_ID);
        stubBorrowerAndCopy(borrower, book());
        when(loanRepository.existsByBook_IdAndStatus(BOOK_ID, LoanStatus.LOST)).thenReturn(false);
        when(loanRepository.existsByBook_IdAndStatus(BOOK_ID, LoanStatus.ACTIVE)).thenReturn(false);
        when(loanRepository.existsByBorrower_UniversityIdAndStatusAndDueAtBefore(
                BORROWER_ID, LoanStatus.ACTIVE, NOW)).thenReturn(true);

        assertEquals("LOAN_BORROWER_OVERDUE", assertThrows(LoanConflictException.class,
                () -> loanService.borrow(BORROWER_ID, BOOK_ID)).getCode());

        verify(loanRepository, never()).saveAndFlush(any());
    }

    /** Verifies the active-loan limit counts only current active loans and rejects the fourth. */
    @Test
    void borrow_rejectsBorrowerAtThreeActiveLoans() {
        User borrower = user(UserRole.STUDENT, BORROWER_ID);
        stubBorrowerAndCopy(borrower, book());
        when(loanRepository.existsByBook_IdAndStatus(BOOK_ID, LoanStatus.LOST)).thenReturn(false);
        when(loanRepository.existsByBook_IdAndStatus(BOOK_ID, LoanStatus.ACTIVE)).thenReturn(false);
        when(loanRepository.existsByBorrower_UniversityIdAndStatusAndDueAtBefore(
                BORROWER_ID, LoanStatus.ACTIVE, NOW)).thenReturn(false);
        when(loanRepository.countByBorrower_UniversityIdAndStatus(BORROWER_ID, LoanStatus.ACTIVE))
                .thenReturn(3L);

        assertEquals("LOAN_LIMIT_REACHED", assertThrows(LoanConflictException.class,
                () -> loanService.borrow(BORROWER_ID, BOOK_ID)).getCode());

        verify(loanRepository, never()).saveAndFlush(any());
    }

    /** Verifies return records the fixed library time and preserves the borrower's history row. */
    @Test
    void returnLoan_recordsReturnForOwnedActiveLoan() {
        Loan loan = activeLoan(user(UserRole.STUDENT, BORROWER_ID), book());
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));

        LoanResponseDTO response = loanService.returnLoan(BORROWER_ID, LOAN_ID);

        assertEquals(LoanStatus.RETURNED, response.status());
        assertEquals(NOW, response.returnedAt());
        assertFalse(response.overdue());
        verify(loanRepository).findByIdForUpdate(LOAN_ID);
    }

    /** Verifies another patron receives the same not-found response as an unknown loan ID. */
    @Test
    void returnLoan_hidesAnotherBorrowersLoan() {
        Loan loan = activeLoan(user(UserRole.STUDENT, BORROWER_ID), book());
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));

        assertThrows(LoanNotFoundException.class, () -> loanService.returnLoan("2025-9999", LOAN_ID));

        assertEquals(LoanStatus.ACTIVE, loan.getStatus());
    }

    /** Verifies returned and lost loans cannot be transitioned a second time by return. */
    @Test
    void returnLoan_rejectsTerminalLoan() {
        User borrower = user(UserRole.STUDENT, BORROWER_ID);
        User staff = user(UserRole.ADMINISTRATOR, STAFF_ID);
        Loan loan = activeLoan(borrower, book());
        loan.markLost(staff, NOW.minusMinutes(1), BigDecimal.ZERO);
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));

        assertEquals("LOAN_NOT_ACTIVE", assertThrows(LoanConflictException.class,
                () -> loanService.returnLoan(BORROWER_ID, LOAN_ID)).getCode());

        assertEquals(LoanStatus.LOST, loan.getStatus());
    }

    /** Verifies an assistant can mark a student loan lost and the service updates the physical copy. */
    @Test
    void markLost_recordsStaffAndMarksCopyLost() {
        User staff = user(UserRole.ADMINISTRATOR, STAFF_ID);
        User borrower = user(UserRole.STUDENT, BORROWER_ID);
        Book copy = book();
        Loan loan = activeLoan(borrower, copy);
        when(userRepository.findByUniversityId(STAFF_ID)).thenReturn(Optional.of(staff));
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));
        when(bookRepository.findByIdForUpdate(BOOK_ID)).thenReturn(Optional.of(copy));

        LoanResponseDTO response = loanService.markLost(STAFF_ID, LOAN_ID);

        assertEquals(LoanStatus.LOST, response.status());
        assertEquals(NOW, response.lostAt());
        assertEquals(STAFF_ID, response.lostByUniversityId());
        assertEquals(BookCopyStatus.LOST, copy.getCopyStatus());
        verify(audit).record(AuditAction.LOAN_MARKED_LOST, AuditEntityType.LOAN, String.valueOf(LOAN_ID), null);
    }

    /** Verifies patrons cannot use the staff-only lost-resolution service operation. */
    @Test
    void markLost_rejectsStudentCaller() {
        when(userRepository.findByUniversityId(BORROWER_ID))
                .thenReturn(Optional.of(user(UserRole.STUDENT, BORROWER_ID)));

        assertThrows(AccessDeniedException.class, () -> loanService.markLost(BORROWER_ID, LOAN_ID));

        verify(loanRepository, never()).findByIdForUpdate(any());
        org.mockito.Mockito.verifyNoInteractions(audit);
    }

    /** Verifies assistants cannot resolve loans belonging to other assistants. */
    @Test
    void markLost_rejectsAssistantTarget() {
        User staff = user(UserRole.ADMINISTRATOR, STAFF_ID);
        Loan loan = activeLoan(user(UserRole.ADMINISTRATOR, "2025-2222"), book());
        when(userRepository.findByUniversityId(STAFF_ID)).thenReturn(Optional.of(staff));
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));

        assertThrows(AccessDeniedException.class, () -> loanService.markLost(STAFF_ID, LOAN_ID));

        verify(bookRepository, never()).findByIdForUpdate(any());
    }

    /** A late return freezes the overdue fine on the loan and reports it as a late return. */
    @Test
    void returnLoan_freezesOverdueFine() {
        // Due 2 days and 1 hour ago: three started days at ₱5.
        Loan loan = new Loan(user(UserRole.STUDENT, BORROWER_ID), book(),
                NOW.minusDays(16).minusHours(1), NOW.minusDays(2).minusHours(1));
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));

        LoanResponseDTO response = loanService.returnLoan(BORROWER_ID, LOAN_ID);

        assertEquals(new BigDecimal("15.00"), loan.getFineAmount());
        assertEquals(LoanOutcome.RETURNED_LATE, response.outcome());
        assertEquals(new BigDecimal("15.00"), response.fine().amount());
        assertFalse(response.fine().settled());
    }

    /** An on-time return stores a zero fine and reports no fine at all. */
    @Test
    void returnLoan_onTimeHasNoFine() {
        Loan loan = activeLoan(user(UserRole.STUDENT, BORROWER_ID), book());
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));

        LoanResponseDTO response = loanService.returnLoan(BORROWER_ID, LOAN_ID);

        assertEquals(new BigDecimal("0.00"), loan.getFineAmount());
        assertEquals(LoanOutcome.RETURNED_ON_TIME, response.outcome());
        assertNull(response.fine());
    }

    /** A lost overdue loan freezes one day of fine plus the ₱19.99 replacement cost. */
    @Test
    void markLost_freezesOverdueFinePlusReplacementCost() {
        User staff = user(UserRole.LIBRARIAN, STAFF_ID);
        Book copy = book();
        Loan loan = new Loan(user(UserRole.FACULTY, BORROWER_ID), copy, NOW.minusDays(15), NOW.minusDays(1));
        when(userRepository.findByUniversityId(STAFF_ID)).thenReturn(Optional.of(staff));
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));
        when(bookRepository.findByIdForUpdate(BOOK_ID)).thenReturn(Optional.of(copy));

        LoanResponseDTO response = loanService.markLost(STAFF_ID, LOAN_ID);

        assertEquals(new BigDecimal("24.99"), loan.getFineAmount());
        assertEquals(LoanOutcome.LOST, response.outcome());
        assertEquals(new BigDecimal("24.99"), response.fine().amount());
    }

    /** Staff settle a fine within scope; the settlement is stored and audited. */
    @Test
    void settleFine_recordsSettlementAndAudits() {
        User staff = user(UserRole.ADMINISTRATOR, STAFF_ID);
        Loan loan = activeLoan(user(UserRole.STUDENT, BORROWER_ID), book());
        loan.markReturned(NOW.minusDays(1), new BigDecimal("10.00"));
        when(userRepository.findByUniversityId(STAFF_ID)).thenReturn(Optional.of(staff));
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));

        LoanResponseDTO response = loanService.settleFine(STAFF_ID, LOAN_ID, FineSettlement.PAID);

        assertTrue(response.fine().settled());
        assertEquals(FineSettlement.PAID, response.fine().settlement());
        assertEquals(NOW, loan.getFineSettledAt());
        verify(audit).record(AuditAction.LOAN_FINE_SETTLED, AuditEntityType.LOAN, String.valueOf(LOAN_ID), null);
    }

    /** Borrowers cannot settle fines, even their own. */
    @Test
    void settleFine_rejectsBorrowerCaller() {
        when(userRepository.findByUniversityId(BORROWER_ID))
                .thenReturn(Optional.of(user(UserRole.STUDENT, BORROWER_ID)));

        assertThrows(AccessDeniedException.class,
                () -> loanService.settleFine(BORROWER_ID, LOAN_ID, FineSettlement.WAIVED));

        verify(loanRepository, never()).findByIdForUpdate(any());
        verifyNoInteractions(audit);
    }

    /** Assistants cannot settle another assistant's fine. */
    @Test
    void settleFine_rejectsOutOfScopeBorrower() {
        User staff = user(UserRole.ADMINISTRATOR, STAFF_ID);
        Loan loan = activeLoan(user(UserRole.ADMINISTRATOR, "2025-2222"), book());
        loan.markReturned(NOW.minusDays(1), new BigDecimal("10.00"));
        when(userRepository.findByUniversityId(STAFF_ID)).thenReturn(Optional.of(staff));
        when(loanRepository.findByIdForUpdate(LOAN_ID)).thenReturn(Optional.of(loan));

        assertThrows(AccessDeniedException.class,
                () -> loanService.settleFine(STAFF_ID, LOAN_ID, FineSettlement.WAIVED));

        assertNull(loan.getFineSettledAt());
        verifyNoInteractions(audit);
    }

    /** The balance adds unsettled frozen fines to live fines on overdue loans. */
    @Test
    void getBorrowerSummary_addsFrozenAndLiveFines() {
        when(userRepository.findByUniversityId(BORROWER_ID))
                .thenReturn(Optional.of(user(UserRole.STUDENT, BORROWER_ID)));
        // Due one day and one minute ago: two started days at ₱5.
        Loan overdue = new Loan(user(UserRole.STUDENT, BORROWER_ID), book(),
                NOW.minusDays(15), NOW.minusDays(1).minusMinutes(1));
        when(loanRepository.findByBorrower_UniversityIdAndStatusAndDueAtBefore(BORROWER_ID, LoanStatus.ACTIVE, NOW))
                .thenReturn(List.of(overdue));
        when(loanRepository.sumUnsettledFrozenFines(BORROWER_ID)).thenReturn(new BigDecimal("15.00"));
        when(loanRepository.countByBorrower_UniversityId(BORROWER_ID)).thenReturn(27L);
        when(loanRepository.countByBorrower_UniversityIdAndStatus(BORROWER_ID, LoanStatus.ACTIVE)).thenReturn(2L);

        BorrowerSummaryDTO summary = loanService.getBorrowerSummary(BORROWER_ID);

        assertEquals(new BigDecimal("25.00"), summary.balance());
        assertEquals(27L, summary.lifetimeBorrowedCount());
        assertEquals(2L, summary.activeLoanCount());
        assertEquals(1L, summary.overdueLoanCount());
        assertEquals("PHP", summary.currency());
        assertEquals(NOW, summary.asOf());
    }

    /** A borrower who owes nothing sees exactly 0.00. */
    @Test
    void getBorrowerSummary_reportsZeroBalanceWithTwoDecimals() {
        when(userRepository.findByUniversityId(BORROWER_ID))
                .thenReturn(Optional.of(user(UserRole.FACULTY, BORROWER_ID)));
        when(loanRepository.findByBorrower_UniversityIdAndStatusAndDueAtBefore(BORROWER_ID, LoanStatus.ACTIVE, NOW))
                .thenReturn(List.of());
        when(loanRepository.sumUnsettledFrozenFines(BORROWER_ID)).thenReturn(BigDecimal.ZERO);

        BorrowerSummaryDTO summary = loanService.getBorrowerSummary(BORROWER_ID);

        assertEquals(new BigDecimal("0.00"), summary.balance());
        assertEquals(0L, summary.lifetimeBorrowedCount());
        assertEquals(0L, summary.overdueLoanCount());
    }

    /** Library staff have no borrowing summary; the service checks the stored role. */
    @Test
    void getBorrowerSummary_rejectsStaff() {
        when(userRepository.findByUniversityId(STAFF_ID))
                .thenReturn(Optional.of(user(UserRole.LIBRARIAN, STAFF_ID)));

        assertThrows(AccessDeniedException.class, () -> loanService.getBorrowerSummary(STAFF_ID));

        verifyNoInteractions(loanRepository);
    }

    /** Verifies librarian history scope includes library assistants. */
    @Test
    void getPatronHistory_allowsLibrarianToViewAssistantHistory() {
        User librarian = user(UserRole.LIBRARIAN, STAFF_ID);
        User assistant = user(UserRole.ADMINISTRATOR, BORROWER_ID);
        when(userRepository.findByUniversityId(STAFF_ID)).thenReturn(Optional.of(librarian));
        when(userRepository.findByUniversityId(BORROWER_ID)).thenReturn(Optional.of(assistant));
        when(loanRepository.findByBorrower_UniversityId(eq(BORROWER_ID), any(Pageable.class)))
                .thenReturn(Page.empty());

        Page<LoanResponseDTO> response = loanService.getPatronHistory(
                STAFF_ID, BORROWER_ID, PageRequest.of(0, 12));

        assertTrue(response.isEmpty());
        verify(loanRepository).findByBorrower_UniversityId(eq(BORROWER_ID), any(Pageable.class));
    }

    /** Verifies assistants cannot inspect another assistant's history. */
    @Test
    void getPatronHistory_rejectsAssistantTargetForAssistantCaller() {
        when(userRepository.findByUniversityId(STAFF_ID))
                .thenReturn(Optional.of(user(UserRole.ADMINISTRATOR, STAFF_ID)));
        when(userRepository.findByUniversityId(BORROWER_ID))
                .thenReturn(Optional.of(user(UserRole.ADMINISTRATOR, BORROWER_ID)));

        assertThrows(AccessDeniedException.class, () -> loanService.getPatronHistory(
                STAFF_ID, BORROWER_ID, PageRequest.of(0, 12)));

        verify(loanRepository, never()).findByBorrower_UniversityId(anyString(), any(Pageable.class));
    }

    /** Verifies paging is clamped and client sorts receive a stable descending ID tie-breaker. */
    @Test
    void getMyHistory_clampsPageAndAddsStableIdSort() {
        when(loanRepository.findByBorrower_UniversityId(eq(BORROWER_ID), any(Pageable.class)))
                .thenReturn(Page.empty());
        Pageable requested = PageRequest.of(2, 150, Sort.by(Sort.Order.asc("status")));

        loanService.getMyHistory(BORROWER_ID, requested);

        ArgumentCaptor<Pageable> safePage = ArgumentCaptor.forClass(Pageable.class);
        verify(loanRepository).findByBorrower_UniversityId(eq(BORROWER_ID), safePage.capture());
        assertEquals(2, safePage.getValue().getPageNumber());
        assertEquals(100, safePage.getValue().getPageSize());
        assertEquals(Sort.Direction.ASC, safePage.getValue().getSort().getOrderFor("status").getDirection());
        assertEquals(Sort.Direction.DESC, safePage.getValue().getSort().getOrderFor("id").getDirection());
    }

    /** Verifies unsupported sort properties are rejected before the repository query runs. */
    @Test
    void getMyHistory_rejectsUnsupportedSortField() {
        Pageable unsafePage = PageRequest.of(0, 12, Sort.by("passwordHash"));

        assertThrows(IllegalArgumentException.class, () -> loanService.getMyHistory(BORROWER_ID, unsafePage));

        verify(loanRepository, never()).findByBorrower_UniversityId(anyString(), any(Pageable.class));
    }

    /** Staff scope, overdue time, and page limits are passed to the repository before counting. */
    @Test
    void getStaffLoans_scopesAssistantQueryAndUsesManilaClock() {
        when(userRepository.findByUniversityId(STAFF_ID))
                .thenReturn(Optional.of(user(UserRole.ADMINISTRATOR, STAFF_ID)));
        when(loanRepository.findStaffLoans(any(), eq(LoanStatus.ACTIVE), eq(true),
                eq(LoanStatus.ACTIVE), eq(NOW), eq(null), any(Pageable.class)))
                .thenReturn(Page.empty());

        loanService.getStaffLoans(STAFF_ID, LoanStatus.ACTIVE, true, null,
                PageRequest.of(1, 150, Sort.by("status")));

        ArgumentCaptor<List<UserRole>> roles = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(loanRepository).findStaffLoans(roles.capture(), eq(LoanStatus.ACTIVE), eq(true),
                eq(LoanStatus.ACTIVE), eq(NOW), eq(null), page.capture());
        assertEquals(List.of(UserRole.STUDENT, UserRole.FACULTY), roles.getValue());
        assertEquals(100, page.getValue().getPageSize());
        assertEquals(1, page.getValue().getPageNumber());
    }

    /** Librarians may include assistant borrowers, while unknown borrowers fail with 404. */
    @Test
    void getStaffLoans_librarianCanFilterAssistantAndUnknownBorrowerFails() {
        when(userRepository.findByUniversityId(STAFF_ID))
                .thenReturn(Optional.of(user(UserRole.LIBRARIAN, STAFF_ID)));
        when(userRepository.findByUniversityId(BORROWER_ID))
                .thenReturn(Optional.of(user(UserRole.ADMINISTRATOR, BORROWER_ID)));
        when(loanRepository.findStaffLoans(any(), eq(null), eq(false),
                eq(LoanStatus.ACTIVE), eq(NOW), eq(BORROWER_ID), any(Pageable.class)))
                .thenReturn(Page.empty());

        loanService.getStaffLoans(STAFF_ID, null, false, BORROWER_ID, PageRequest.of(0, 12));
        verify(loanRepository).findStaffLoans(eq(List.of(UserRole.STUDENT, UserRole.FACULTY,
                UserRole.ADMINISTRATOR)), eq(null), eq(false), eq(LoanStatus.ACTIVE), eq(NOW),
                eq(BORROWER_ID), any(Pageable.class));

        assertThrows(UserNotFoundException.class, () -> loanService.getStaffLoans(
                STAFF_ID, null, false, "2025-9999", PageRequest.of(0, 12)));
    }

    /** A valid patron token cannot call the staff service even if the route gate is bypassed. */
    @Test
    void getStaffLoans_rejectsPatronAndUnsupportedSort() {
        when(userRepository.findByUniversityId(STAFF_ID))
                .thenReturn(Optional.of(user(UserRole.STUDENT, STAFF_ID)));
        assertThrows(AccessDeniedException.class, () -> loanService.getStaffLoans(
                STAFF_ID, null, false, null, PageRequest.of(0, 12)));

        when(userRepository.findByUniversityId(STAFF_ID))
                .thenReturn(Optional.of(user(UserRole.ADMINISTRATOR, STAFF_ID)));
        assertThrows(IllegalArgumentException.class, () -> loanService.getStaffLoans(
                STAFF_ID, null, false, null, PageRequest.of(0, 12, Sort.by("borrower.passwordHash"))));
        verify(loanRepository, never()).findStaffLoans(any(), any(), eq(false), any(),
                any(), any(), any(Pageable.class));
    }

    /** Configures repository results for a borrower and an available physical copy. */
    private void stubAvailableBorrow(User borrower, Book copy) {
        stubBorrowerAndCopy(borrower, copy);
        when(loanRepository.existsByBook_IdAndStatus(BOOK_ID, LoanStatus.LOST)).thenReturn(false);
        when(loanRepository.existsByBook_IdAndStatus(BOOK_ID, LoanStatus.ACTIVE)).thenReturn(false);
        when(loanRepository.existsByBorrower_UniversityIdAndStatusAndDueAtBefore(
                borrower.getUniversityId(), LoanStatus.ACTIVE, NOW)).thenReturn(false);
        when(loanRepository.countByBorrower_UniversityIdAndStatus(
                borrower.getUniversityId(), LoanStatus.ACTIVE)).thenReturn(0L);
    }

    /** Configures the locked patron and physical copy lookups shared by checkout scenarios. */
    private void stubBorrowerAndCopy(User borrower, Book copy) {
        when(userRepository.findByUniversityIdForUpdate(borrower.getUniversityId()))
                .thenReturn(Optional.of(borrower));
        when(bookRepository.findByIdForUpdate(BOOK_ID)).thenReturn(Optional.of(copy));
    }

    /** Creates a minimal user entity with the supplied persisted role and university ID. */
    private User user(UserRole role, String universityId) {
        User user = new User();
        user.setId(1L);
        user.setUniversityId(universityId);
        user.setUserRole(role);
        return user;
    }

    /** Creates one in-collection physical copy used by service scenarios. */
    private Book book() {
        Book copy = new Book("1984", "George Orwell", "Dystopian", new BigDecimal("19.99"));
        copy.setId(BOOK_ID);
        return copy;
    }

    /** Creates an active loan whose due time falls in the future for the fixed library clock. */
    private Loan activeLoan(User borrower, Book copy) {
        return new Loan(borrower, copy, NOW.minusDays(1), NOW.plusDays(13));
    }
}
