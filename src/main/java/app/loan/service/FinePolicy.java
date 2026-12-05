package app.loan.service;

import app.loan.config.FineProperties;
import app.loan.entity.Loan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * The library's fine rules, in Philippine pesos. This is the only place fine amounts are calculated.
 *
 * <ul>
 *   <li>Each started 24-hour period after the due time costs the daily rate; returning exactly at the due time
 *       costs nothing.</li>
 *   <li>A loan's overdue fine never exceeds its copy's replacement cost.</li>
 *   <li>A lost copy costs its overdue fine up to the loss plus the replacement cost.</li>
 *   <li>Loans due before the effective date accrue no overdue fine, and losses recorded before it carry no
 *       replacement charge, so turning the policy on never creates debt for past events.</li>
 * </ul>
 *
 * <p>All amounts use scale 2 with half-up rounding. Closed loans store the amount assessed when they closed; only
 * active loans are calculated live.</p>
 */
@Component
@EnableConfigurationProperties(FineProperties.class)
public class FinePolicy {

    /** ISO 4217 code for every amount this policy produces. */
    public static final String CURRENCY = "PHP";

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    private final FineProperties properties;

    /**
     * Creates the policy from validated configuration.
     *
     * @param properties daily rate and effective date
     */
    public FinePolicy(FineProperties properties) {
        this.properties = properties;
    }

    /**
     * Calculates the fine owed on a loan right now, without changing it.
     *
     * @param loan the loan, with its book available for an active loan's cap
     * @param now current library-local time
     * @return the live overdue fine for an active loan, otherwise the stored amount or zero
     */
    public BigDecimal currentFine(Loan loan, LocalDateTime now) {
        // Active loans accrue as time passes; closed loans keep the amount frozen when they closed.
        if (loan.isActive()) {
            return overdueFine(loan.getDueAt(), now, loan.getBook().getReplacementCost());
        }
        return loan.getFineAmount() == null ? ZERO : loan.getFineAmount();
    }

    /**
     * Assesses the fine to freeze when the borrower returns a loan.
     *
     * @param loan the active loan being returned
     * @param returnedAt library-local return time
     * @return the overdue fine, zero when returned on time
     */
    public BigDecimal assessReturn(Loan loan, LocalDateTime returnedAt) {
        return overdueFine(loan.getDueAt(), returnedAt, loan.getBook().getReplacementCost());
    }

    /**
     * Assesses the charge to freeze when staff marks a loan lost.
     *
     * @param loan the active loan being closed as lost
     * @param lostAt library-local time the loss is recorded
     * @return the overdue fine up to the loss plus the replacement cost when the policy applies
     */
    public BigDecimal assessLoss(Loan loan, LocalDateTime lostAt) {
        BigDecimal replacementCost = loan.getBook().getReplacementCost();
        BigDecimal overdue = overdueFine(loan.getDueAt(), lostAt, replacementCost);
        // A loss recorded before the policy started carries no replacement charge.
        BigDecimal replacement = lostAt.isBefore(properties.effectiveFrom().atStartOfDay())
                ? ZERO : replacementCost.setScale(2, RoundingMode.HALF_UP);
        return overdue.add(replacement);
    }

    /**
     * Calculates the overdue fine for a loan due at one time and closed or evaluated at another.
     *
     * @param dueAt library-local due time
     * @param end library-local return, loss, or evaluation time
     * @param replacementCost the copy's replacement cost, which caps the fine
     * @return the capped fine, zero when not overdue or due before the policy started
     */
    BigDecimal overdueFine(LocalDateTime dueAt, LocalDateTime end, BigDecimal replacementCost) {
        // Loans due before the effective date were made under the old no-fines rule.
        if (dueAt.isBefore(properties.effectiveFrom().atStartOfDay()) || !end.isAfter(dueAt)) {
            return ZERO;
        }

        // Every started 24-hour period counts as a full day: one minute late is one day.
        Duration late = Duration.between(dueAt, end);
        long days = late.toDays();
        if (late.minusDays(days).isPositive()) {
            days++;
        }

        BigDecimal fine = properties.dailyRate().multiply(BigDecimal.valueOf(days));
        return fine.min(replacementCost).setScale(2, RoundingMode.HALF_UP);
    }
}
