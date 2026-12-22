package app.auth.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

/**
 * Deployment-controlled issuer, audience, signing key, previous verification keys, and maximum access-token lifetime.
 *
 * @param issuer the token issuer
 * @param audience the single accepted audience
 * @param secretBase64 the current HS256 key: it signs every new token and verifies tokens it signed
 * @param previousSecretsBase64 retired keys that still verify (never sign) tokens during a rotation; empty normally
 * @param accessTokenTtlSeconds the token lifetime, at most 15 minutes
 */
@Validated
@ConfigurationProperties(prefix = "libro.security.jwt")
public record JwtProperties(
        @NotBlank String issuer,
        @NotBlank String audience,
        @NotBlank String secretBase64,
        List<String> previousSecretsBase64,
        @Positive @Max(900) long accessTokenTtlSeconds
) {

    /** Treats a missing previous-key list as empty and drops blank entries from a comma-separated value. */
    @ConstructorBinding
    public JwtProperties {
        previousSecretsBase64 = previousSecretsBase64 == null ? List.of() : previousSecretsBase64.stream()
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList();
    }

    /**
     * Creates settings with no previous keys.
     *
     * @param issuer the token issuer
     * @param audience the single accepted audience
     * @param secretBase64 the current HS256 key
     * @param accessTokenTtlSeconds the token lifetime
     */
    public JwtProperties(String issuer, String audience, String secretBase64, long accessTokenTtlSeconds) {
        this(issuer, audience, secretBase64, List.of(), accessTokenTtlSeconds);
    }
}
