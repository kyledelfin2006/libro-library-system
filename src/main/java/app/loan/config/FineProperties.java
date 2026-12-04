package app.loan.config;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Settings for overdue and lost-copy fines. Invalid values stop startup rather than produce wrong fines.
 *
 * @param dailyRate PHP charged for each started 24-hour period a loan is overdue; zero turns overdue fines off
 * @param effectiveFrom first Manila calendar day the policy applies: loans due earlier accrue no overdue fine,
 *                      and losses recorded earlier carry no replacement charge
 */
@Validated
@ConfigurationProperties(prefix = "libro.fines")
public record FineProperties(
        @NotNull @DecimalMin("0.00") @Digits(integer = 8, fraction = 2) BigDecimal dailyRate,
        @NotNull LocalDate effectiveFrom
) {
}
