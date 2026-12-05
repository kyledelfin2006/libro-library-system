package app.loan.entity;

/**
 * How library staff closed a loan's outstanding fine. Either way the fine stops counting toward the balance.
 */
public enum FineSettlement {
    /** The borrower paid the full fine at the circulation desk. */
    PAID,
    /** Staff forgave the full fine. */
    WAIVED
}
