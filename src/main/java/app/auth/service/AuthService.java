package app.auth.service;

import app.auth.config.JwtProperties;
import app.auth.dto.LoginRequestDTO;
import app.auth.dto.TokenResponseDTO;
import app.auth.exception.LoginThrottledException;
import app.user.entity.enums.UserRole;
import app.user.validation.PasswordPolicy;
import app.user.repository.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/** Authenticates submitted credentials through Spring Security and issues a local access token. */
@Service
public class AuthService {

    private final AuthenticationManager authenticationManager;
    private final JwtEncoder jwtEncoder;
    private final JwtProperties jwtProperties;
    private final MeterRegistry meterRegistry;
    private final UserRepository userRepository;
    private final LoginThrottleService loginThrottle;

    /**
     * Creates the login service.
     *
     * @param authenticationManager existing user lookup and BCrypt authentication provider
     * @param jwtEncoder Nimbus-backed signer configured with the deployment key
     * @param jwtProperties trusted issuer, audience, and token lifetime
     * @param meterRegistry metrics registry for login outcome counters; a throwaway registry is used in slices without one
     * @param userRepository reads the stored recovery flag after credentials are authenticated
     * @param loginThrottle per-account failure counter that blocks distributed password guessing
     */
    public AuthService(AuthenticationManager authenticationManager,
                       JwtEncoder jwtEncoder,
                       JwtProperties jwtProperties,
                       ObjectProvider<MeterRegistry> meterRegistry,
                       UserRepository userRepository,
                       LoginThrottleService loginThrottle) {
        this.authenticationManager = authenticationManager;
        this.jwtEncoder = jwtEncoder;
        this.jwtProperties = jwtProperties;
        this.meterRegistry = meterRegistry.getIfAvailable(SimpleMeterRegistry::new);
        this.userRepository = userRepository;
        this.loginThrottle = loginThrottle;
    }

    /**
     * Increments the login outcome counter. Only the outcome is tagged: account identifiers would create unbounded
     * metric cardinality and put personal data in the metrics system.
     */
    private void recordLogin(String result) {
        meterRegistry.counter("libro.auth.logins", "result", result).increment();
    }

    /**
     * Verifies credentials and signs a token containing only the authenticated identity and role.
     *
     * @param request validated login credentials
     * @return a Bearer token with a lifetime no longer than the configured 15-minute maximum
     */
    public TokenResponseDTO login(LoginRequestDTO request) {
        String universityId = request.getUniversityId();

        // Refuse a blocked ID before any password work, the same way whether or not the account exists.
        try {
            loginThrottle.requireNotBlocked(universityId);
        } catch (LoginThrottledException e) {
            recordLogin("throttled");
            throw e;
        }

        // BCrypt has a 72-byte input boundary; reject multibyte overlength input before password work.
        if (!PasswordPolicy.isWithinBcryptByteLimit(request.getPassword())) {
            recordLogin("failure");
            loginThrottle.recordFailure(universityId);
            throw new BadCredentialsException("University ID or password is incorrect");
        }

        Authentication authentication;

        try {
            authentication = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(universityId, request.getPassword()));
        } catch (AuthenticationException e) {
            // Count rejected credentials so a password-guessing burst is visible to alerting, count the failure
            // against this ID (which may start a block), then rethrow unchanged.
            recordLogin("failure");
            loginThrottle.recordFailure(universityId);
            throw e;
        }

        // A correct password ends the failure streak for this ID.
        loginThrottle.recordSuccess(authentication.getName());
        recordLogin("success");
        String role = authenticatedLibroRole(authentication);
        // Read the stored account after authentication: its password version goes into the token, so a later change
        // or reset revokes it, and its recovery flag is reported the same way GET /app/users/me reports it.
        app.user.entity.User account = userRepository.findByUniversityId(authentication.getName())
                .orElseThrow(() -> new AuthenticationServiceException("Authenticated account no longer exists"));
        Instant issuedAt = Instant.now();
        Instant expiresAt = issuedAt.plusSeconds(jwtProperties.accessTokenTtlSeconds());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(jwtProperties.issuer())
                .subject(authentication.getName())
                .audience(List.of(jwtProperties.audience()))
                .claim("roles", List.of(role))
                .claim(AccountStateService.PASSWORD_VERSION_CLAIM, account.getPasswordVersion())
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .build();

        // The configured encoder and this header both pin the supported algorithm to HS256.
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new TokenResponseDTO(token, "Bearer", jwtProperties.accessTokenTtlSeconds(),
                account.isMustChangePassword());
    }

    /**
     * Extracts exactly one supported Libro role from the authenticated principal.
     *
     * @param authentication successful result returned by Spring Security's manager
     * @return the enum role name for the signed token claim
     */
    private String authenticatedLibroRole(Authentication authentication) {
        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith("ROLE_"))
                .map(authority -> authority.substring("ROLE_".length()))
                .toList();

        if (roles.size() != 1 || Arrays.stream(UserRole.values())
                .noneMatch(role -> role.name().equals(roles.getFirst()))) {
            throw new AuthenticationServiceException("Authenticated account has invalid role configuration");
        }
        return roles.getFirst();
    }
}
