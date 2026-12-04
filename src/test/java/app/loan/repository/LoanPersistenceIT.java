package app.loan.repository;

import app.LibraryApplication;
import app.book.entity.Book;
import app.book.repository.BookRepository;
import app.global.time.LibraryTime;
import app.loan.dto.BorrowerSummaryDTO;
import app.loan.dto.LoanResponseDTO;
import app.loan.entity.FineSettlement;
import app.loan.entity.Loan;
import app.loan.entity.LoanStatus;
import app.loan.service.LoanService;
import app.user.entity.User;
import app.user.entity.enums.UserCourse;
import app.user.entity.enums.UserRole;
import app.user.repository.UserRepository;
import app.support.PostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PostgreSQL integration checks for loan lifecycle and V4 database invariants. */
@ActiveProfiles("test")
@SpringBootTest(classes = LibraryApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestConfig.class)
@ResourceLock("postgres")
class LoanPersistenceIT {

    private static final AtomicInteger FIXTURE_SEQUENCE = new AtomicInteger();

    @Autowired
    private LoanRepository loanRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private BookRepository bookRepository;

    @Autowired
    private LoanService loanService;

    /** Verifies a returned loan and return time survive a PostgreSQL transaction boundary. */
    @Test
    void returningLoanPersistsTerminalHistory() {
        User borrower = createStudent();
        Book copy = createBook();
        LocalDateTime borrowedAt = LocalDateTime.now().minusDays(1);
        Loan loan = loanRepository.saveAndFlush(
                new Loan(borrower, copy, borrowedAt, borrowedAt.plusDays(14)));

        try {
            LoanResponseDTO response = loanService.returnLoan(borrower.getUniversityId(), loan.getId());
            Loan reloaded = loanRepository.findById(loan.getId()).orElseThrow();

            assertEquals(LoanStatus.RETURNED, response.status());
            assertEquals(LoanStatus.RETURNED, reloaded.getStatus());
            assertNotNull(reloaded.getReturnedAt());
            // PostgreSQL TIMESTAMP rounds Java nanoseconds to its microsecond precision.
            Duration persistenceDifference = Duration.between(response.returnedAt(), reloaded.getReturnedAt()).abs();
            assertTrue(persistenceDifference.compareTo(Duration.ofNanos(1_000)) <= 0);
        } finally {
            // Remove the history row first because its foreign keys intentionally restrict deletion.
            loanRepository.deleteById(loan.getId());
            userRepository.deleteById(borrower.getId());
            bookRepository.deleteById(copy.getId());
        }
    }

    /** Verifies PostgreSQL's partial unique index allows only one active loan per physical copy. */
    @Test
    void databaseRejectsSecondActiveLoanForSameCopy() {
        User borrower = createStudent();
        Book copy = createBook();
        LocalDateTime borrowedAt = LocalDateTime.now().minusHours(1);
        Loan firstLoan = loanRepository.saveAndFlush(
                new Loan(borrower, copy, borrowedAt, borrowedAt.plusDays(14)));

        try {
            Loan duplicate = new Loan(borrower, copy, borrowedAt.plusMinutes(1), borrowedAt.plusDays(14));

            assertThrows(DataIntegrityViolationException.class, () -> loanRepository.saveAndFlush(duplicate));
            assertEquals(1, loanRepository.countByBorrower_UniversityIdAndStatus(
                    borrower.getUniversityId(), LoanStatus.ACTIVE));
        } finally {
            // Preserve the invariant during the test, then remove fixtures in foreign-key order.
            loanRepository.deleteById(firstLoan.getId());
            userRepository.deleteById(borrower.getId());
            bookRepository.deleteById(copy.getId());
        }
    }

    /** Verifies borrower and copy rows with loan history cannot be deleted. */
    @Test
    void databaseRestrictsDeletingBorrowerAndCopyWithLoanHistory() {
        User borrower = createStudent();
        Book copy = createBook();
        LocalDateTime borrowedAt = LocalDateTime.now().minusHours(1);
        Loan loan = loanRepository.saveAndFlush(
                new Loan(borrower, copy, borrowedAt, borrowedAt.plusDays(14)));

        try {
            assertThrows(DataIntegrityViolationException.class, () -> bookRepository.deleteById(copy.getId()));
            assertThrows(DataIntegrityViolationException.class, () -> userRepository.deleteById(borrower.getId()));
            assertEquals(LoanStatus.ACTIVE, loanRepository.findById(loan.getId()).orElseThrow().getStatus());
        } finally {
            // Remove the loan before either referenced entity so historical rows are never orphaned.
            loanRepository.deleteById(loan.getId());
            userRepository.deleteById(borrower.getId());
            bookRepository.deleteById(copy.getId());
        }
    }

    /** PostgreSQL counts only role-scoped and filtered rows before applying page limits. */
    @Test
    void staffLoanQueryScopesAndFiltersBeforePagination() {
        User student = createStudent();
        User faculty = createStaffLikeUser(UserRole.FACULTY);
        User assistant = createStaffLikeUser(UserRole.ADMINISTRATOR);
        Book firstCopy = createBook();
        Book secondCopy = createBook();
        Book thirdCopy = createBook();
        LocalDateTime now = LocalDateTime.of(2026, 10, 19, 10, 30);
        Loan overdue = loanRepository.saveAndFlush(new Loan(student, firstCopy,
                now.minusDays(15), now.minusDays(1)));
        Loan current = loanRepository.saveAndFlush(new Loan(faculty, secondCopy,
                now.minusDays(1), now.plusDays(13)));
        Loan old = new Loan(assistant, thirdCopy, now.minusDays(30), now.minusDays(16));
        old.markReturned(now.minusDays(20), java.math.BigDecimal.ZERO);
        old = loanRepository.saveAndFlush(old);

        try {
            var firstPage = loanRepository.findStaffLoans(List.of(UserRole.STUDENT, UserRole.FACULTY),
                    null, false, LoanStatus.ACTIVE, now, null,
                    PageRequest.of(0, 1, Sort.by("id")));
            assertEquals(2, firstPage.getTotalElements());
            assertEquals(1, firstPage.getNumberOfElements());

            var overduePage = loanRepository.findStaffLoans(List.of(UserRole.STUDENT, UserRole.FACULTY),
                    LoanStatus.ACTIVE, true, LoanStatus.ACTIVE, now, null, PageRequest.of(0, 12));
            assertEquals(1, overduePage.getTotalElements());
            assertEquals(student.getUniversityId(), overduePage.getContent().getFirst().getBorrower().getUniversityId());

            var librarianPage = loanRepository.findStaffLoans(List.of(UserRole.STUDENT, UserRole.FACULTY,
                    UserRole.ADMINISTRATOR), null, false, LoanStatus.ACTIVE, now,
                    assistant.getUniversityId(), PageRequest.of(0, 12));
            assertEquals(1, librarianPage.getTotalElements());
            assertEquals(LoanStatus.RETURNED, librarianPage.getContent().getFirst().getStatus());
        } finally {
            loanRepository.deleteAllById(List.of(overdue.getId(), current.getId(), old.getId()));
            userRepository.deleteAllById(List.of(student.getId(), faculty.getId(), assistant.getId()));
            bookRepository.deleteAllById(List.of(firstCopy.getId(), secondCopy.getId(), thirdCopy.getId()));
        }
    }

    /** PostgreSQL sums only unsettled frozen fines and the service adds live fines on overdue loans. */
    @Test
    void borrowerSummaryCountsHistoryAndAddsUnsettledFines() {
        User borrower = createStudent();
        User staff = createStaffLikeUser(UserRole.LIBRARIAN);
        Book shared = createBook();
        Book other = createBook();
        LocalDateTime now = LibraryTime.now();
        Loan lateUnsettled = new Loan(borrower, shared, now.minusDays(40), now.minusDays(26));
        lateUnsettled.markReturned(now.minusDays(23), new BigDecimal("15.00"));
        Loan lateSettled = new Loan(borrower, shared, now.minusDays(30), now.minusDays(16));
        lateSettled.markReturned(now.minusDays(14), new BigDecimal("10.00"));
        lateSettled.settleFine(staff, FineSettlement.PAID, now.minusDays(13));
        // Due one day and one minute ago on a ₱10.00 copy: two started days, ₱10.00, at the cap.
        Loan overdue = new Loan(borrower, shared, now.minusDays(15), now.minusDays(1).minusMinutes(1));
        Loan current = new Loan(borrower, other, now.minusDays(1), now.plusDays(13));
        List<Loan> loans = loanRepository.saveAllAndFlush(List.of(lateUnsettled, lateSettled, overdue, current));

        try {
            assertEquals(0, new BigDecimal("15.00").compareTo(
                    loanRepository.sumUnsettledFrozenFines(borrower.getUniversityId())));

            BorrowerSummaryDTO summary = loanService.getBorrowerSummary(borrower.getUniversityId());

            assertEquals(4, summary.lifetimeBorrowedCount());
            assertEquals(2, summary.activeLoanCount());
            assertEquals(1, summary.overdueLoanCount());
            assertEquals(new BigDecimal("25.00"), summary.balance());

            Loan reloaded = loanRepository.findById(lateSettled.getId()).orElseThrow();
            assertEquals(FineSettlement.PAID, reloaded.getFineSettlement());
            assertEquals(0, new BigDecimal("10.00").compareTo(reloaded.getFineAmount()));
        } finally {
            loanRepository.deleteAllById(loans.stream().map(Loan::getId).toList());
            userRepository.deleteAllById(List.of(borrower.getId(), staff.getId()));
            bookRepository.deleteAllById(List.of(shared.getId(), other.getId()));
        }
    }

    /** A borrower with no loans owes exactly 0.00; the empty SUM comes back as zero, not null. */
    @Test
    void borrowerSummaryIsZeroWithoutLoans() {
        User borrower = createStudent();

        try {
            BorrowerSummaryDTO summary = loanService.getBorrowerSummary(borrower.getUniversityId());

            assertEquals(0, summary.lifetimeBorrowedCount());
            assertEquals(new BigDecimal("0.00"), summary.balance());
        } finally {
            userRepository.deleteById(borrower.getId());
        }
    }

    /** Returning an overdue loan through the service stores the fine in the V8 column. */
    @Test
    void returningOverdueLoanPersistsFrozenFine() {
        User borrower = createStudent();
        Book copy = createBook();
        LocalDateTime now = LibraryTime.now();
        // Due 30 hours ago: two started days at ₱5.
        Loan loan = loanRepository.saveAndFlush(new Loan(borrower, copy, now.minusDays(15), now.minusHours(30)));

        try {
            loanService.returnLoan(borrower.getUniversityId(), loan.getId());

            Loan reloaded = loanRepository.findById(loan.getId()).orElseThrow();
            assertEquals(0, new BigDecimal("10.00").compareTo(reloaded.getFineAmount()));
        } finally {
            loanRepository.deleteById(loan.getId());
            userRepository.deleteById(borrower.getId());
            bookRepository.deleteById(copy.getId());
        }
    }

    /** Creates a non-student fixture with a valid V3 role and no student course. */
    private User createStaffLikeUser(UserRole role) {
        int sequence = Math.floorMod(FIXTURE_SEQUENCE.incrementAndGet(), 10_000);
        String universityId = String.format("6%03d-%04d", sequence / 10, sequence);
        User user = new User();
        user.setUniversityId(universityId);
        user.setPasswordHash("test-only-hash");
        user.setFirstName("Integration");
        user.setLastName("Reader");
        user.setEmail(universityId + "@example.test");
        user.setUserRole(role);
        return userRepository.saveAndFlush(user);
    }

    /** Creates a valid student account with unique test-only identifiers. */
    private User createStudent() {
        int sequence = Math.floorMod(FIXTURE_SEQUENCE.incrementAndGet(), 10_000);
        String universityId = String.format("7%03d-%04d", sequence / 10, sequence);
        User borrower = new User();
        borrower.setUniversityId(universityId);
        borrower.setPasswordHash("test-only-hash");
        borrower.setFirstName("Integration");
        borrower.setLastName("Borrower");
        borrower.setEmail(universityId + "@example.test");
        borrower.setUserRole(UserRole.STUDENT);
        borrower.setUserCourse(UserCourse.IS);
        // Persist the role/course combination that satisfies the V2 account constraints.
        return userRepository.saveAndFlush(borrower);
    }

    /** Creates one loanable test copy with a generated database ID. */
    private Book createBook() {
        // Each scenario receives a distinct physical-copy row for isolated assertions.
        return bookRepository.saveAndFlush(
                new Book("Integration title", "Integration author", "Test", new BigDecimal("10.00")));
    }
}
