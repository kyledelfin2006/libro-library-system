package app.auth.service;

import app.user.entity.User;
import app.user.repository.UserRepository;
import java.util.List;
import java.util.Optional;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Checks a validated Bearer token against the account's current stored state on every authenticated request.
 * <p>
 * The JWT signature only proves what was true at sign-in. This check closes the gap without a token denylist: a token
 * stops working as soon as its account is deleted, its role no longer matches, or its password changed after the token
 * was issued (tracked by a password version counter, V9). It also enforces {@code mustChangePassword} on the server: until the owner replaces a staff-set or
 * librarian-chosen password, the token reaches only the routes needed to read the profile and change the password.
 * </p>
 */
@Service
public class AccountStateService {

    /** The outcome of checking a token against its account. */
    public enum Decision {
        /** The account is current and the request may continue to route authorization. */
        ALLOW,
        /** The account was deleted, its role changed, or its password changed after the token was issued. */
        STALE_TOKEN,
        /** The owner must change the password before using any other route. */
        PASSWORD_CHANGE_REQUIRED
    }

    /** Token claim holding the account's password version when the token was issued. */
    public static final String PASSWORD_VERSION_CLAIM = "pwv";

    private final UserRepository userRepository;

    /**
     * Creates the checker.
     *
     * @param userRepository reads the current account state for the token subject
     */
    public AccountStateService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /**
     * Decides whether a validated token may continue to the requested route.
     *
     * @param jwt the validated access token
     * @param method the HTTP method of the request
     * @param servletPath the request path within the application
     * @return the decision for this request
     */
    @Transactional(readOnly = true)
    public Decision evaluate(Jwt jwt, String method, String servletPath) {
        Optional<User> account = userRepository.findByUniversityId(jwt.getSubject());
        // A deleted account must not keep acting until its token expires.
        if (account.isEmpty()) {
            return Decision.STALE_TOKEN;
        }
        User user = account.get();

        // The token carries exactly one role (JwtConfiguration validates that); it must still be the stored role.
        Object roles = jwt.getClaims().get("roles");
        if (!(roles instanceof List<?> list) || !list.equals(List.of(user.getUserRole().name()))) {
            return Decision.STALE_TOKEN;
        }

        // A token issued before the last password change belongs to a session the change was meant to end. The token
        // carries the password version it was issued under (absent means 0, as for every account before V9); an exact
        // counter avoids comparing clocks, whose issued-at claim has only whole-second precision.
        if (passwordVersion(jwt) != user.getPasswordVersion()) {
            return Decision.STALE_TOKEN;
        }

        // While a change is required, allow only reading the own profile and the owner password change.
        if (user.isMustChangePassword() && !isPasswordChangeRoute(user.getUniversityId(), method, servletPath)) {
            return Decision.PASSWORD_CHANGE_REQUIRED;
        }
        return Decision.ALLOW;
    }

    /**
     * Reads the password version the token was issued under.
     *
     * @param jwt the validated token
     * @return the {@value #PASSWORD_VERSION_CLAIM} claim, or 0 when absent; -1 (never a stored value) when malformed
     */
    private static long passwordVersion(Jwt jwt) {
        Object claim = jwt.getClaims().get(PASSWORD_VERSION_CLAIM);
        if (claim == null) {
            return 0;
        }
        return claim instanceof Number number ? number.longValue() : -1;
    }

    /** Returns whether the route is one an account with a required password change may still use. */
    private static boolean isPasswordChangeRoute(String universityId, String method, String servletPath) {
        return ("GET".equals(method) && "/app/users/me".equals(servletPath))
                || ("PUT".equals(method) && ("/app/users/" + universityId + "/password").equals(servletPath));
    }
}
