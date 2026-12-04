package app.loan.service;

import app.book.entity.Book;
import app.loan.config.FineProperties;
import app.loan.entity.Loan;
import app.user.entity.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Unit tests for the PHP fine rules: day counting, the replacement-cost cap, losses, and the effective date. */
class FinePolicyTest {

    /** ₱5 per day since 1 January 2026; the fixtures below are all due after that date. */
    private final FinePolicy policy = TestFinePolicies.standard();

    private static final LocalDateTime DUE = LocalDateTime.of(2026, 10, 28, 15, 30);
    private static final BigDecimal COST = new BigDecimal("19.99");

    /** Each started 24-hour period after the due time is one ₱5 day; at or before the due time costs nothing. */
    @ParameterizedTest(name = "{0} after due -> {1}")
    @CsvSource({
            "-PT1H,        0.00",
            "PT0S,         0.00",
            "PT1M,         5.00",
            "PT24H,        5.00",
            "PT24H0.001S,  10.00",
            "P3D,          15.00",
            "P3DT1M,       19.99",
            "P30D,         19.99"
    })
    void overdueFine_countsStartedDaysAndCapsAtReplacementCost(String afterDue, String expected) {
        LocalDateTime end = DUE.plus(Duration.parse(afterDue));

        assertEquals(new BigDecimal(expected), policy.overdueFine(DUE, end, COST));
    }

    /** A cheap copy caps the fine sooner than the daily rate would. */
    @Test
    void overdueFine_capsAtCheapReplacementCost() {
        assertEquals(new BigDecimal("7.50"), policy.overdueFine(DUE, DUE.plusDays(10), new BigDecimal("7.5")));
    }

    /** Loans due before the policy started were made under the no-fines rule. */
    @Test
    void overdueFine_ignoresLoansDueBeforeEffectiveDate() {
        LocalDateTime dueBefore = TestFinePolicies.EFFECTIVE_FROM.atStartOfDay().minusMinutes(1);

        assertEquals(new BigDecimal("0.00"), policy.overdueFine(dueBefore, dueBefore.plusDays(60), COST));
    }

    /** A loan due exactly at the start of the effective date is covered. */
    @Test
    void overdueFine_coversLoansDueAtStartOfEffectiveDate() {
        LocalDateTime dueAtStart = TestFinePolicies.EFFECTIVE_FROM.atStartOfDay();

        assertEquals(new BigDecimal("5.00"), policy.overdueFine(dueAtStart, dueAtStart.plusHours(1), COST));
    }

    /** A zero rate turns overdue fines off. */
    @Test
    void overdueFine_isZeroWhenRateIsZero() {
        FinePolicy free = new FinePolicy(new FineProperties(BigDecimal.ZERO, LocalDate.of(2026, 1, 1)));

        assertEquals(new BigDecimal("0.00"), free.overdueFine(DUE, DUE.plusDays(5), COST));
    }

    /** A lost overdue copy costs the overdue fine up to the loss plus the replacement cost. */
    @Test
    void assessLoss_addsReplacementCostToOverdueFine() {
        Loan loan = loanDue(DUE);

        assertEquals(new BigDecimal("29.99"), policy.assessLoss(loan, DUE.plusDays(2)));
    }

    /** A copy lost before it was due costs only its replacement. */
    @Test
    void assessLoss_beforeDueChargesReplacementOnly() {
        Loan loan = loanDue(DUE);

        assertEquals(new BigDecimal("19.99"), policy.assessLoss(loan, DUE.minusDays(3)));
    }

    /** A loss recorded before the policy started carries no charge at all. */
    @Test
    void assessLoss_beforeEffectiveDateChargesNothing() {
        LocalDateTime oldDue = LocalDateTime.of(2025, 12, 1, 9, 0);
        Loan loan = loanDue(oldDue);

        assertEquals(new BigDecimal("0.00"), policy.assessLoss(loan, oldDue.plusDays(10)));
    }

    /** A return freezes only the overdue fine. */
    @Test
    void assessReturn_chargesOverdueFineOnly() {
        assertEquals(new BigDecimal("10.00"), policy.assessReturn(loanDue(DUE), DUE.plusDays(1).plusSeconds(1)));
    }

    /** An active loan's fine is live and grows with the clock. */
    @Test
    void currentFine_isLiveForActiveLoan() {
        Loan loan = loanDue(DUE);

        assertEquals(new BigDecimal("5.00"), policy.currentFine(loan, DUE.plusHours(2)));
        assertEquals(new BigDecimal("10.00"), policy.currentFine(loan, DUE.plusHours(26)));
    }

    /** A closed loan reports its frozen fine, even when the rate has since changed. */
    @Test
    void currentFine_usesFrozenAmountForClosedLoan() {
        Loan loan = loanDue(DUE);
        loan.markReturned(DUE.plusDays(3), new BigDecimal("15.00"));
        FinePolicy higherRate = new FinePolicy(new FineProperties(new BigDecimal("50.00"), LocalDate.of(2026, 1, 1)));

        assertEquals(new BigDecimal("15.00"), higherRate.currentFine(loan, DUE.plusDays(40)));
    }

    /** A loan closed before fines existed has no stored amount and owes nothing. */
    @Test
    void currentFine_isZeroForLegacyClosedLoan() {
        Loan loan = loanDue(DUE);
        loan.markReturned(DUE.plusDays(3), null);

        assertEquals(new BigDecimal("0.00"), policy.currentFine(loan, DUE.plusDays(40)));
    }

    /** Builds an active loan on a ₱19.99 copy due at the given time. */
    private static Loan loanDue(LocalDateTime dueAt) {
        Book copy = new Book("1984", "George Orwell", "Dystopian", COST);
        return new Loan(new User(), copy, dueAt.minusDays(14), dueAt);
    }
}
