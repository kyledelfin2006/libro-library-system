package app.loan.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Account totals for the authenticated borrower's dashboard.
 *
 * @param lifetimeBorrowedCount every loan the borrower ever made, whatever its status
 * @param activeLoanCount loans still out
 * @param overdueLoanCount loans still out and past due
 * @param balance unsettled fines in PHP, including live fines on overdue loans; 0.00 when nothing is owed
 * @param currency always PHP
 * @param asOf Asia/Manila local time the balance was calculated
 */
@Schema(description = "Borrower account totals. The balance includes fines still accruing on overdue loans.",
        example = "{\"lifetimeBorrowedCount\":27,\"activeLoanCount\":2,\"overdueLoanCount\":1,\"balance\":35.00,\"currency\":\"PHP\",\"asOf\":\"2026-12-05T14:02:11\"}")
public record BorrowerSummaryDTO(
        @Schema(description = "Every loan ever made, including returned and lost ones.", example = "27")
        long lifetimeBorrowedCount,
        @Schema(description = "Loans still checked out.", example = "2")
        long activeLoanCount,
        @Schema(description = "Checked-out loans past their due time.", example = "1")
        long overdueLoanCount,
        @Schema(description = "Unsettled fines in PHP with two decimals; 0.00 when nothing is owed.", example = "35.00")
        BigDecimal balance,
        @Schema(description = "Currency of the balance.", example = "PHP")
        String currency,
        @Schema(description = "Asia/Manila local time the balance was calculated.", example = "2026-12-05T14:02:11")
        LocalDateTime asOf
) {
}
