package app.loan.entity;

/**
 * What a loan means to its borrower at a point in time, derived from the stored status and the clock.
 *
 * <p>{@link LoanStatus} is the stored lifecycle; this outcome is what history screens display. It separates an
 * on-time return from a late one and an active loan from an overdue one, which the status alone cannot.</p>
 */
public enum LoanOutcome {
    /** Still out and not yet past its due time. */
    ON_LOAN,
    /** Still out and past its due time. */
    OVERDUE,
    /** Returned at or before its due time. */
    RETURNED_ON_TIME,
    /** Returned after its due time. */
    RETURNED_LATE,
    /** Closed by staff as a lost copy. */
    LOST
}
