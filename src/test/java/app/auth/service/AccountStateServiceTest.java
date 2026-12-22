package app.auth.service;

import app.auth.service.AccountStateService.Decision;
import app.user.entity.User;
import app.user.entity.enums.UserRole;
import app.user.repository.UserRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Pins each account-state decision applied to a validated Bearer token. */
class AccountStateServiceTest {

    private static final String ID = "2025-4321";
    private static final Instant ISSUED = Instant.parse("2026-12-20T10:00:00Z");

    private final UserRepository repository = mock(UserRepository.class);
    private final AccountStateService service = new AccountStateService(repository);
    private User user;

    @BeforeEach
    void storedAccount() {
        user = new User();
        user.setUniversityId(ID);
        user.setUserRole(UserRole.STUDENT);
        when(repository.findByUniversityId(ID)).thenReturn(Optional.of(user));
    }

    private static Jwt token(String role, Instant issuedAt) {
        return Jwt.withTokenValue("t").header("alg", "HS256").subject(ID).claim("roles", List.of(role))
                .issuedAt(issuedAt).expiresAt(issuedAt.plusSeconds(900)).build();
    }

    private static Jwt token(String role, Instant issuedAt, int passwordVersion) {
        return Jwt.withTokenValue("t").header("alg", "HS256").subject(ID).claim("roles", List.of(role))
                .claim(AccountStateService.PASSWORD_VERSION_CLAIM, passwordVersion)
                .issuedAt(issuedAt).expiresAt(issuedAt.plusSeconds(900)).build();
    }

    /** A current account with a matching role and no later password change proceeds. */
    @Test
    void currentAccountIsAllowed() {
        assertThat(service.evaluate(token("STUDENT", ISSUED), "GET", "/app/books/query")).isEqualTo(Decision.ALLOW);
    }

    /** A deleted account's token stops working before it expires. */
    @Test
    void deletedAccountIsStale() {
        when(repository.findByUniversityId(ID)).thenReturn(Optional.empty());
        assertThat(service.evaluate(token("STUDENT", ISSUED), "GET", "/app/books/query"))
                .isEqualTo(Decision.STALE_TOKEN);
    }

    /** A token whose role no longer matches the stored role is rejected. */
    @Test
    void changedRoleIsStale() {
        assertThat(service.evaluate(token("ADMINISTRATOR", ISSUED), "GET", "/app/books/query"))
                .isEqualTo(Decision.STALE_TOKEN);
    }

    /**
     * A password change revokes every token issued under the earlier version, even one issued in the same second;
     * a token issued after the change carries the new version. A token without the claim counts as version 0.
     */
    @Test
    void passwordChangeRevokesEarlierTokens() {
        user.setPasswordVersion(1);
        assertThat(service.evaluate(token("STUDENT", ISSUED), "GET", "/app/books/query"))
                .isEqualTo(Decision.STALE_TOKEN);
        assertThat(service.evaluate(token("STUDENT", ISSUED, 0), "GET", "/app/books/query"))
                .isEqualTo(Decision.STALE_TOKEN);
        assertThat(service.evaluate(token("STUDENT", ISSUED, 1), "GET", "/app/books/query"))
                .isEqualTo(Decision.ALLOW);
    }

    /** A required password change limits the token to the profile read and the owner's own password route. */
    @Test
    void requiredChangeAllowsOnlyThePasswordRoutes() {
        user.setMustChangePassword(true);
        Jwt jwt = token("STUDENT", ISSUED);
        assertThat(service.evaluate(jwt, "GET", "/app/users/me")).isEqualTo(Decision.ALLOW);
        assertThat(service.evaluate(jwt, "PUT", "/app/users/" + ID + "/password")).isEqualTo(Decision.ALLOW);
        assertThat(service.evaluate(jwt, "PUT", "/app/users/2025-0001/password"))
                .isEqualTo(Decision.PASSWORD_CHANGE_REQUIRED);
        assertThat(service.evaluate(jwt, "POST", "/app/loans/7")).isEqualTo(Decision.PASSWORD_CHANGE_REQUIRED);
        assertThat(service.evaluate(jwt, "GET", "/app/books/query")).isEqualTo(Decision.PASSWORD_CHANGE_REQUIRED);
    }
}
