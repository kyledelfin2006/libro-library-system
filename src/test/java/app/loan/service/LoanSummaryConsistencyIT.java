package app.loan.service;

import app.LibraryApplication;
import app.book.entity.Book;
import app.book.repository.BookRepository;
import app.loan.dto.BorrowerSummaryDTO;
import app.loan.entity.Loan;
import app.loan.entity.LoanStatus;
import app.loan.repository.LoanRepository;
import app.support.PostgresTestConfig;
import app.user.entity.User;
import app.user.entity.enums.UserCourse;
import app.user.entity.enums.UserRole;
import app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * Proves the borrower summary reads one database snapshot on PostgreSQL.
 * <p>
 * The summary loads overdue active loans, prices their live fines, then sums the fines frozen on closed loans. The
 * {@link FinePolicy} spy commits a return of the overdue loan from another thread exactly between those reads. At
 * READ COMMITTED the later sum would see the frozen fine and the balance would charge the same loan twice; the
 * summary's REPEATABLE READ transaction must keep it out. Not {@code @Transactional}: the return has to commit in
 * its own transaction while the summary's transaction is still open.
 * </p>
 */
@ActiveProfiles("test")
@SpringBootTest(classes = LibraryApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestConfig.class)
@ResourceLock("postgres")
class LoanSummaryConsistencyIT {

    @Autowired
    private LoanService loanService;
    @Autowired
    private LoanRepository loanRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private BookRepository bookRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private Clock libraryClock;
    @MockitoSpyBean
    private FinePolicy finePolicy;

    /** A return committed mid-summary is not counted both as a live fine and as a frozen fine. */
    @Test
    void returnCommittedDuringSummaryIsNotChargedTwice() {
        User borrower = createStudent();
        // A high replacement cost keeps the overdue fine below the cap, so a double charge stays visible.
        Book copy = bookRepository.saveAndFlush(new Book("Snapshot copy", "Test Author", "Test",
                new BigDecimal("500.00")));
        try {
            Long loanId = loanService.borrow(borrower.getUniversityId(), copy.getId()).loanId();
            // Due three and a half days ago: four started overdue days, far from a day boundary during the test.
            // The borrow time moves back too, because the schema requires the due time to follow it.
            LocalDateTime dueAt = LocalDateTime.now(libraryClock).minusDays(3).minusHours(12);
            jdbcTemplate.update("UPDATE loans SET borrowed_at = ?, due_at = ? WHERE id = ?",
                    dueAt.minusDays(14), dueAt, loanId);

            // The first live-fine calculation happens after the overdue query and before the frozen-fine sum.
            AtomicBoolean returned = new AtomicBoolean();
            doAnswer(invocation -> {
                if (returned.compareAndSet(false, true)) {
                    // A separate thread gets its own transaction, which commits before the summary continues.
                    CompletableFuture.runAsync(() -> loanService.returnLoan(borrower.getUniversityId(), loanId))
                            .get(30, TimeUnit.SECONDS);
                }
                return invocation.callRealMethod();
            }).when(finePolicy).currentFine(any(Loan.class), any(LocalDateTime.class));

            BorrowerSummaryDTO summary = loanService.getBorrowerSummary(borrower.getUniversityId());

            Loan closed = loanRepository.findById(loanId).orElseThrow();
            assertTrue(returned.get(), "the return must run inside the summary");
            assertEquals(LoanStatus.RETURNED, closed.getStatus());
            assertEquals(new BigDecimal("20.00"), closed.getFineAmount());
            // The summary saw the loan as overdue and active, and charged its fine exactly once.
            assertEquals(new BigDecimal("20.00"), summary.balance());
            assertEquals(1, summary.activeLoanCount());
            assertEquals(1, summary.overdueLoanCount());
        } finally {
            loanRepository.deleteAll(loanRepository.findAll().stream()
                    .filter(loan -> loan.getBorrower().getId().equals(borrower.getId()))
                    .toList());
            userRepository.deleteById(borrower.getId());
            bookRepository.deleteById(copy.getId());
        }
    }

    /** Creates a valid student with test-only identifiers. */
    private User createStudent() {
        User borrower = new User();
        borrower.setUniversityId("8999-9901");
        borrower.setPasswordHash("test-only-hash");
        borrower.setFirstName("Snapshot");
        borrower.setLastName("Borrower");
        borrower.setEmail("8999-9901@example.test");
        borrower.setUserRole(UserRole.STUDENT);
        borrower.setUserCourse(UserCourse.IS);
        return userRepository.saveAndFlush(borrower);
    }
}
