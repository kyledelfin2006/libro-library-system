package app.loan.entity;

import app.book.entity.Book;
import app.user.entity.User;
import app.loan.exception.LoanConflictException;
import jakarta.persistence.Access;
import jakarta.persistence.AccessType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * One checkout event connecting one patron to one physical book copy.
 */
@Entity
@Table(name = "loans")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Access(AccessType.FIELD)
public class Loan {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User borrower;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "book_id", nullable = false)
    private Book book;

    @Column(name = "borrowed_at", nullable = false, updatable = false)
    private LocalDateTime borrowedAt;

    @Column(name = "due_at", nullable = false, updatable = false)
    private LocalDateTime dueAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private LoanStatus status = LoanStatus.ACTIVE;

    @Column(name = "returned_at")
    private LocalDateTime returnedAt;

    @Column(name = "lost_at")
    private LocalDateTime lostAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "lost_by_user_id")
    private User lostBy;

    /** Fine in PHP frozen when the loan closed; null while active and for loans closed before fines existed. */
    @Column(name = "fine_amount", precision = 10, scale = 2)
    private BigDecimal fineAmount;

    @Column(name = "fine_settled_at")
    private LocalDateTime fineSettledAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "fine_settled_by_user_id")
    private User fineSettledBy;

    @Enumerated(EnumType.STRING)
    @Column(name = "fine_settlement", length = 16)
    private FineSettlement fineSettlement;

    /**
     * Creates a new active loan for an authenticated patron and copy.
     *
     * @param borrower the student or faculty member borrowing the copy
     * @param book the physical copy being borrowed
     * @param borrowedAt the Manila local time at checkout
     * @param dueAt the Manila local time when the copy is due
     */
    public Loan(User borrower, Book book, LocalDateTime borrowedAt, LocalDateTime dueAt) {
        this.borrower = borrower;
        this.book = book;
        this.borrowedAt = borrowedAt;
        this.dueAt = dueAt;
        this.status = LoanStatus.ACTIVE;
    }

    /**
     * Returns whether this borrowing event is still active.
     *
     * @return true only while the loan has not been returned or marked lost
     */
    public boolean isActive() {
        return status == LoanStatus.ACTIVE;
    }

    /**
     * Calculates whether this active loan has passed its deadline.
     *
     * @param now the current library-local time
     * @return true when this loan is active and the current time is after its due time
     */
    public boolean isOverdue(LocalDateTime now) {
        // Overdue is derived from the clock and never stored as a boolean.
        return isActive() && now.isAfter(dueAt);
    }

    /**
     * Describes this loan for the borrower at the given time.
     *
     * @param now the current library-local time
     * @return the display outcome derived from status, due time, and return time
     */
    public LoanOutcome outcome(LocalDateTime now) {
        // Returned exactly at the due time counts as on time, matching the overdue rule.
        return switch (status) {
            case ACTIVE -> isOverdue(now) ? LoanOutcome.OVERDUE : LoanOutcome.ON_LOAN;
            case RETURNED -> returnedAt.isAfter(dueAt) ? LoanOutcome.RETURNED_LATE : LoanOutcome.RETURNED_ON_TIME;
            case LOST -> LoanOutcome.LOST;
        };
    }

    /**
     * Records that the borrower returned this copy and freezes the fine owed for it.
     *
     * @param returnedAt the Manila local time the copy was returned
     * @param fine the fine in PHP assessed at return, zero when returned on time
     * @throws LoanConflictException if the loan is already returned or lost
     */
    public void markReturned(LocalDateTime returnedAt, BigDecimal fine) {
        // Only an active borrowing event can transition to returned.
        requireActive();
        this.returnedAt = returnedAt;
        this.status = LoanStatus.RETURNED;
        this.fineAmount = fine;
    }

    /**
     * Records that authorized library staff resolved this loan as a lost copy.
     *
     * @param staff the authenticated librarian or library assistant recording the loss
     * @param lostAt the Manila local time the loss was recorded
     * @param fine the charge in PHP assessed for the loss, frozen with the loan
     * @throws LoanConflictException if the loan is already returned or lost
     */
    public void markLost(User staff, LocalDateTime lostAt, BigDecimal fine) {
        // A lost state closes the borrowing event without claiming the book was returned.
        requireActive();
        this.lostAt = lostAt;
        this.lostBy = staff;
        this.status = LoanStatus.LOST;
        this.fineAmount = fine;
    }

    /**
     * Tells whether this loan carries a frozen fine that staff has not yet settled.
     *
     * @return true when a positive fine is stored and no settlement is recorded
     */
    public boolean hasUnsettledFine() {
        return fineAmount != null && fineAmount.signum() > 0 && fineSettledAt == null;
    }

    /**
     * Records that staff closed this loan's whole fine as paid or waived.
     *
     * @param staff the authenticated librarian or library assistant recording the settlement
     * @param settlement whether the fine was paid or waived
     * @param settledAt the Manila local time the settlement was recorded
     * @throws LoanConflictException if the loan has no settleable fine or is already settled
     */
    public void settleFine(User staff, FineSettlement settlement, LocalDateTime settledAt) {
        // Check the already-settled case first so a repeat request gets the more specific code.
        if (fineSettledAt != null) {
            throw new LoanConflictException("This fine is already settled", "FINE_ALREADY_SETTLED");
        }
        // Active loans have no frozen fine yet, and a zero fine has nothing to settle.
        if (!hasUnsettledFine()) {
            throw new LoanConflictException("This loan has no fine to settle", "FINE_NOT_SETTLEABLE");
        }
        this.fineSettledAt = settledAt;
        this.fineSettledBy = staff;
        this.fineSettlement = settlement;
    }

    /**
     * Rejects a second terminal transition for this loan.
     *
     * @throws LoanConflictException if the loan is no longer active
     */
    private void requireActive() {
        // Keep the transition rule in the entity so every service path follows it.
        if (!isActive()) {
            throw new LoanConflictException("Loan is no longer active", "LOAN_NOT_ACTIVE");
        }
    }
}
