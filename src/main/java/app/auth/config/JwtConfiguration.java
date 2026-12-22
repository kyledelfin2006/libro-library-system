package app.auth.config;

import app.user.entity.enums.UserRole;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;

/** Configures the Nimbus encoder, strict Libro token validation, and role conversion. */
@Configuration
@EnableConfigurationProperties(JwtProperties.class)
public class JwtConfiguration {

    private static final int MINIMUM_KEY_BYTES = 32;
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    /**
     * Decodes the environment-provided key and rejects malformed or undersized secret material at startup.
     *
     * @param properties configured Base64 signing key
     * @return the HMAC key shared by token issue and validation
     */
    @Bean
    public SecretKey jwtSecretKey(JwtProperties properties) {
        return decodeKey(properties.secretBase64(), "LIBRO_JWT_SECRET_BASE64");
    }

    /**
     * Creates a Nimbus encoder that always signs Libro tokens with HS256 and the current key. The key carries a
     * {@code kid} derived from its bytes, and the encoder writes it into every token header, so verification can tell
     * which key signed a token while a rotation is in progress.
     *
     * @param key validated HMAC key
     * @return the HS256 token encoder
     */
    @Bean
    public JwtEncoder jwtEncoder(SecretKey key) {
        OctetSequenceKey jwk = new OctetSequenceKey.Builder(key)
                .keyID(keyId(key))
                .algorithm(JWSAlgorithm.HS256)
                .keyUse(KeyUse.SIGNATURE)
                .build();
        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(jwk)));
    }

    /**
     * Creates a decoder that verifies the signature and all required Libro claims.
     * <p>
     * It accepts tokens signed by the current key or by any key in {@code LIBRO_JWT_PREVIOUS_SECRETS_BASE64}. To rotate,
     * move the old key into the previous list and set a new current key; after one token lifetime (15 minutes) remove
     * the old key. Nobody is signed out by the switch.
     * </p>
     *
     * @param key validated HMAC key
     * @param properties trusted issuer, audience, lifetime settings, and retired keys
     * @return the HS256 decoder used by Resource Server
     */
    @Bean
    public JwtDecoder jwtDecoder(SecretKey key, JwtProperties properties) {
        OAuth2TokenValidator<Jwt> issuerAndTime = new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(CLOCK_SKEW),
                new JwtIssuerValidator(properties.issuer()));
        OAuth2TokenValidator<Jwt> audience = jwt -> jwt.getAudience().size() == 1
                && jwt.getAudience().contains(properties.audience())
                ? OAuth2TokenValidatorResult.success()
                : invalidToken();
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                issuerAndTime, audience, libroClaimsValidator(properties));

        // The current key first, then each retired key that may still have live tokens during a rotation.
        List<SecretKey> keys = new ArrayList<>();
        keys.add(key);
        for (String previous : properties.previousSecretsBase64()) {
            keys.add(decodeKey(previous, "LIBRO_JWT_PREVIOUS_SECRETS_BASE64"));
        }
        List<JwtDecoder> decoders = keys.stream().map(each -> {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(each).macAlgorithm(MacAlgorithm.HS256).build();
            decoder.setJwtValidator(validator);
            return (JwtDecoder) decoder;
        }).toList();
        return decoders.size() == 1 ? decoders.getFirst() : token -> decodeWithAnyKey(decoders, token);
    }

    /**
     * Tries each key in order. A claim failure (expired, wrong audience) means the signature already matched, so it is
     * final; only a signature mismatch moves on to the next key.
     *
     * @param decoders one decoder per accepted key, current key first
     * @param token the compact token
     * @return the verified token
     * @throws JwtException if no key verifies the token, or its claims are invalid
     */
    private static Jwt decodeWithAnyKey(List<JwtDecoder> decoders, String token) {
        JwtException firstFailure = null;
        for (JwtDecoder decoder : decoders) {
            try {
                return decoder.decode(token);
            } catch (JwtValidationException claimsRejected) {
                throw claimsRejected;
            } catch (JwtException signatureOrFormat) {
                if (firstFailure == null) {
                    firstFailure = signatureOrFormat;
                }
            }
        }
        throw firstFailure;
    }

    /**
     * Converts the single validated role name to the existing Spring ROLE_ authority.
     *
     * @return converter applied to each validated Bearer request
     */
    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName("roles");
        roles.setAuthorityPrefix("ROLE_");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(roles);
        return converter;
    }

    /**
     * Requires a non-empty subject, one supported role, and an issued lifetime within policy.
     *
     * @param properties configured maximum token lifetime
     * @return generic validation failure for invalid claims
     */
    private OAuth2TokenValidator<Jwt> libroClaimsValidator(JwtProperties properties) {
        return jwt -> {
            Object roleClaim = jwt.getClaims().get("roles");
            boolean oneKnownRole = roleClaim instanceof Collection<?> roles
                    && roles.size() == 1
                    && roles.iterator().next() instanceof String roleName
                    && Arrays.stream(UserRole.values()).anyMatch(role -> role.name().equals(roleName));
            Instant issuedAt = jwt.getIssuedAt();
            Instant expiresAt = jwt.getExpiresAt();
            boolean validLifetime = issuedAt != null
                    && expiresAt != null
                    && expiresAt.isAfter(issuedAt)
                    && !expiresAt.isAfter(issuedAt.plusSeconds(properties.accessTokenTtlSeconds()))
                    && !issuedAt.isAfter(Instant.now().plus(CLOCK_SKEW));

            return jwt.getSubject() != null && !jwt.getSubject().isBlank() && oneKnownRole && validLifetime
                    ? OAuth2TokenValidatorResult.success()
                    : invalidToken();
        };
    }

    /**
     * Decodes one Base64 key and enforces the 256-bit minimum.
     *
     * @param base64 the configured value
     * @param variable the environment variable named in startup errors
     * @return the HMAC key
     */
    private static SecretKey decodeKey(String base64, String variable) {
        final byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(variable + " must contain valid Base64", exception);
        }

        if (keyBytes.length < MINIMUM_KEY_BYTES) {
            throw new IllegalStateException(variable + " must decode to at least 32 bytes");
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    /**
     * Derives a stable, non-secret key ID: the first 8 bytes of the key's SHA-256 digest, in hex. It names the key in
     * token headers and logs without revealing it.
     *
     * @param key the HMAC key
     * @return a 16-character hex key ID
     */
    static String keyId(SecretKey key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getEncoded());
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /** Returns a generic token failure without echoing sensitive claim values. */
    private static OAuth2TokenValidatorResult invalidToken() {
        return OAuth2TokenValidatorResult.failure(
                new OAuth2Error("invalid_token", "Invalid access token", null));
    }
}
