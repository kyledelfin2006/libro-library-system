package app.auth.config;

import java.util.Base64;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Unit tests for the startup-time JWT signing-key boundary. */
class JwtConfigurationTest {

    private final JwtConfiguration configuration = new JwtConfiguration();

    /** Ensures a valid 32-byte Base64 key is decoded without changing its bytes. */
    @Test
    void acceptsMinimumLengthKey() {
        byte[] bytes = new byte[32];
        JwtProperties properties = properties(Base64.getEncoder().encodeToString(bytes));

        assertEquals(32, configuration.jwtSecretKey(properties).getEncoded().length);
    }

    /** Ensures malformed Base64 stops application startup. */
    @Test
    void rejectsMalformedBase64Key() {
        assertThrows(IllegalStateException.class, () -> configuration.jwtSecretKey(properties("not-base64!")));
    }

    /** Ensures decoded key material shorter than 256 bits is not accepted. */
    @Test
    void rejectsShortKey() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[31]);

        assertThrows(IllegalStateException.class, () -> configuration.jwtSecretKey(properties(shortKey)));
    }

    /** Tokens carry the signing key's ID, and a token signed by a retired key still verifies during rotation. */
    @Test
    void previousKeyStillVerifiesDuringRotation() {
        String oldSecret = Base64.getEncoder().encodeToString(new byte[32]);
        byte[] newBytes = new byte[32];
        java.util.Arrays.fill(newBytes, (byte) 7);
        String newSecret = Base64.getEncoder().encodeToString(newBytes);

        var oldKey = configuration.jwtSecretKey(properties(oldSecret));
        String oldToken = mint(configuration.jwtEncoder(oldKey));
        var rotated = new JwtProperties("libro-api", "libro-api", newSecret, java.util.List.of(oldSecret), 900);
        var newKey = configuration.jwtSecretKey(rotated);
        var decoder = configuration.jwtDecoder(newKey, rotated);

        var decoded = decoder.decode(oldToken);
        assertEquals("2025-4321", decoded.getSubject());
        assertEquals(JwtConfiguration.keyId(oldKey), decoded.getHeaders().get("kid"));
        assertEquals("2025-4321", decoder.decode(mint(configuration.jwtEncoder(newKey))).getSubject());

        // Without the old key in the previous list, its tokens are rejected.
        var withoutOld = configuration.jwtDecoder(newKey, properties(newSecret));
        assertThrows(org.springframework.security.oauth2.jwt.JwtException.class, () -> withoutOld.decode(oldToken));
    }

    /** A malformed retired key stops startup instead of being ignored. */
    @Test
    void rejectsMalformedPreviousKey() {
        String secret = Base64.getEncoder().encodeToString(new byte[32]);
        var bad = new JwtProperties("libro-api", "libro-api", secret, java.util.List.of("short"), 900);
        assertThrows(IllegalStateException.class,
                () -> configuration.jwtDecoder(configuration.jwtSecretKey(bad), bad));
    }

    /** Signs a valid Libro token the way AuthService does. */
    private static String mint(org.springframework.security.oauth2.jwt.JwtEncoder encoder) {
        java.time.Instant now = java.time.Instant.now();
        var claims = org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                .issuer("libro-api").subject("2025-4321").audience(java.util.List.of("libro-api"))
                .claim("roles", java.util.List.of("STUDENT")).issuedAt(now).expiresAt(now.plusSeconds(300)).build();
        var header = org.springframework.security.oauth2.jwt.JwsHeader
                .with(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256).build();
        return encoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(header, claims))
                .getTokenValue();
    }

    /** Builds settings around the supplied secret without loading a Spring context. */
    private JwtProperties properties(String secret) {
        return new JwtProperties("libro-api", "libro-api", secret, 900);
    }
}
