package app.loan.entity;

import app.book.entity.Book;
import app.loan.exception.LoanConflictException;
import app.user.entity.User;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for the loan's derived outcome and its fine-settlement transition. */
class LoanFineTest {

    private static final LocalDateTime DUE = LocalDateTime.of(2026, 10, 28, 15, 30);

    /** An active loan is on loan up to and including its due time, then overdue. */
    @Test
    void outcome_activeLoanBecomesOverdueAfterDueTime() {
        Loan loan = loan();

        assertEquals(LoanOutcome.ON_LOAN, loan.outcome(DUE));
        assertEquals(LoanOutcome.OVERDUE, loan.outcome(DUE.plusSeconds(1)));
    }

    /** A return exactly at the due time is on time; any later is late. */
    @Test
    void outcome_distinguishesOnTimeAndLateReturns() {
        Loan onTime = loan();
        onTime.markReturned(DUE, BigDecimal.ZERO);
        Loan late = loan();
        late.markReturned(DUE.plusMinutes(1), new BigDecimal("5.00"));

        assertEquals(LoanOutcome.RETURNED_ON_TIME, onTime.outcome(DUE.plusDays(30)));
        assertEquals(LoanOutcome.RETURNED_LATE, late.outcome(DUE.plusDays(30)));
    }

    /** A lost loan reports lost whatever the clock says. */
    @Test
    void outcome_lostLoanIsLost() {
        Loan loan = loan();
        loan.markLost(new User(), DUE.plusDays(2), new BigDecimal("29.99"));

        assertEquals(LoanOutcome.LOST, loan.outcome(DUE.plusDays(5)));
        assertEquals(new BigDecimal("29.99"), loan.getFineAmount());
    }

    /** Settling records who settled it, how, and when, and the fine stops being owed. */
    @Test
    void settleFine_recordsSettlement() {
        Loan loan = loan();
        loan.markReturned(DUE.plusDays(1), new BigDecimal("5.00"));
        User staff = new User();

        loan.settleFine(staff, FineSettlement.PAID, DUE.plusDays(2));

        assertSame(staff, loan.getFineSettledBy());
        assertEquals(FineSettlement.PAID, loan.getFineSettlement());
        assertEquals(DUE.plusDays(2), loan.getFineSettledAt());
        assertFalse(loan.hasUnsettledFine());
    }

    /** An active loan has no frozen fine yet, so there is nothing to settle. */
    @Test
    void settleFine_rejectsActiveLoan() {
        Loan loan = loan();

        assertEquals("FINE_NOT_SETTLEABLE", assertThrows(LoanConflictException.class,
                () -> loan.settleFine(new User(), FineSettlement.WAIVED, DUE.plusDays(3))).getCode());
        assertNull(loan.getFineSettledAt());
    }

    /** On-time and pre-policy returns carry no fine to settle. */
    @Test
    void settleFine_rejectsZeroAndLegacyFines() {
        Loan onTime = loan();
        onTime.markReturned(DUE, new BigDecimal("0.00"));
        Loan legacy = loan();
        legacy.markReturned(DUE.plusDays(3), null);

        assertEquals("FINE_NOT_SETTLEABLE", assertThrows(LoanConflictException.class,
                () -> onTime.settleFine(new User(), FineSettlement.PAID, DUE)).getCode());
        assertEquals("FINE_NOT_SETTLEABLE", assertThrows(LoanConflictException.class,
                () -> legacy.settleFine(new User(), FineSettlement.PAID, DUE)).getCode());
    }

    /** A second settlement is rejected and leaves the first one in place. */
    @Test
    void settleFine_rejectsRepeatSettlement() {
        Loan loan = loan();
        loan.markReturned(DUE.plusDays(1), new BigDecimal("5.00"));
        loan.settleFine(new User(), FineSettlement.PAID, DUE.plusDays(2));

        assertEquals("FINE_ALREADY_SETTLED", assertThrows(LoanConflictException.class,
                () -> loan.settleFine(new User(), FineSettlement.WAIVED, DUE.plusDays(3))).getCode());
        assertEquals(FineSettlement.PAID, loan.getFineSettlement());
        assertTrue(loan.getFineAmount().signum() > 0);
    }

    /** Builds an active 14-day loan due at {@link #DUE}. */
    private static Loan loan() {
        return new Loan(new User(), new Book("1984", "George Orwell", "Dystopian", new BigDecimal("19.99")),
                DUE.minusDays(14), DUE);
    }
}
