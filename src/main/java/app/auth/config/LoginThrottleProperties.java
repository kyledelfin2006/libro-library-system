package app.auth.config;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Per-account sign-in throttle. After {@code maxFailures} failed sign-ins for one university ID within
 * {@code windowSeconds}, further attempts for that ID are refused for {@code blockSeconds}, from any IP address.
 *
 * @param maxFailures failures allowed within one window before the ID is blocked
 * @param windowSeconds length of the counting window
 * @param blockSeconds how long a blocked ID stays blocked
 */
@Validated
@ConfigurationProperties(prefix = "libro.security.login-throttle")
public record LoginThrottleProperties(
        @Positive int maxFailures,
        @Positive long windowSeconds,
        @Positive long blockSeconds
) {
}
