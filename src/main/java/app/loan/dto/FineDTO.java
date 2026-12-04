package app.loan.dto;

import app.loan.entity.FineSettlement;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;

/**
 * The fine attached to one loan, in Philippine pesos.
 *
 * @param amount fine in PHP: live for an active overdue loan, frozen once the loan closed
 * @param settled true once staff recorded the fine as paid or waived
 * @param settlement how the fine was settled, or null while it is still owed
 */
@Schema(description = "Fine on one loan in PHP. Absent (null) when the loan carries no fine.")
public record FineDTO(
        @Schema(description = "Amount in PHP with two decimals. Grows daily while the loan is active and overdue.", example = "15.00")
        BigDecimal amount,
        @Schema(description = "True once staff recorded the fine as paid or waived.", example = "false")
        boolean settled,
        @Schema(description = "PAID or WAIVED once settled; null while owed.", nullable = true)
        FineSettlement settlement
) {
}
