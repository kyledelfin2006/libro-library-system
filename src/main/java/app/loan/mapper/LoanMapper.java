package app.loan.mapper;

import app.loan.dto.FineDTO;
import app.loan.dto.LoanResponseDTO;
import app.loan.entity.Loan;
import app.loan.service.FinePolicy;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Maps the loan entity into its public response contract.
 */
@Component
public class LoanMapper {

    private final FinePolicy finePolicy;

    /**
     * Creates the mapper.
     *
     * @param finePolicy calculates the live or frozen fine shown on each loan
     */
    public LoanMapper(FinePolicy finePolicy) {
        this.finePolicy = finePolicy;
    }

    /**
     * Builds a response and calculates the overdue state, outcome, and fine at the supplied time.
     *
     * @param loan persisted loan entity
     * @param now current Asia/Manila local time
     * @return response DTO without exposing JPA entities
     */
    public LoanResponseDTO toResponse(Loan loan, LocalDateTime now) {
        // Read the associated borrower, copy, and staff audit data inside the service transaction.
        return new LoanResponseDTO(
                loan.getId(),
                loan.getBorrower().getUniversityId(),
                loan.getBook().getId(),
                loan.getBook().getTitle(),
                loan.getBorrowedAt(),
                loan.getDueAt(),
                loan.getReturnedAt(),
                loan.getStatus(),
                loan.isOverdue(now),
                loan.getLostAt(),
                loan.getLostBy() == null ? null : loan.getLostBy().getUniversityId(),
                loan.outcome(now),
                toFine(loan, now)
        );
    }

    /**
     * Builds the fine part of a response, omitting it when the loan carries no fine.
     *
     * @param loan loan whose fine is reported
     * @param now current Asia/Manila local time for an active loan's live fine
     * @return the fine, or null when the amount is zero
     */
    private FineDTO toFine(Loan loan, LocalDateTime now) {
        BigDecimal amount = finePolicy.currentFine(loan, now);
        // A zero fine can never be settled, so it is reported as no fine at all.
        if (amount.signum() == 0) {
            return null;
        }
        return new FineDTO(amount, loan.getFineSettledAt() != null, loan.getFineSettlement());
    }
}
