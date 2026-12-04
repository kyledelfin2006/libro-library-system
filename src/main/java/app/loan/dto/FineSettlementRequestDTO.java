package app.loan.dto;

import app.loan.entity.FineSettlement;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

/**
 * Staff request to close a loan's whole fine.
 *
 * @param settlement PAID when the borrower paid, WAIVED when staff forgave it
 */
@Schema(description = "How staff closed the loan's whole fine. Partial payments are not supported.")
public record FineSettlementRequestDTO(
        @Schema(description = "PAID or WAIVED.", example = "PAID", requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull FineSettlement settlement
) {
}
