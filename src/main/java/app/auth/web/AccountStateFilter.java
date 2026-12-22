package app.auth.web;

import app.auth.service.AccountStateService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Runs after Bearer authentication and before route authorization, applying {@link AccountStateService} to every
 * request that carries a validated token. Public requests without a token pass through untouched.
 * <p>
 * It is created by {@code SecurityConfig} rather than registered as a component, so it runs only inside the security
 * filter chain and never a second time as a plain servlet filter.
 * </p>
 */
public class AccountStateFilter extends OncePerRequestFilter {

    private final AccountStateService accountStateService;

    /**
     * Creates the filter.
     *
     * @param accountStateService decides whether the token's account may continue
     */
    public AccountStateFilter(AccountStateService accountStateService) {
        this.accountStateService = accountStateService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken token)) {
            chain.doFilter(request, response);
            return;
        }
        switch (accountStateService.evaluate(token.getToken(), request.getMethod(), request.getServletPath())) {
            case ALLOW -> chain.doFilter(request, response);
            case STALE_TOKEN -> {
                // Treat the token as invalid: forget the authentication and send the standard Bearer challenge.
                SecurityContextHolder.clearContext();
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"invalid_token\"");
                JsonSecurityErrorHandler.write(response, HttpStatus.UNAUTHORIZED, "Unauthorized",
                        "Authentication is required or the token is invalid", null);
            }
            case PASSWORD_CHANGE_REQUIRED -> JsonSecurityErrorHandler.write(response, HttpStatus.FORBIDDEN,
                    "Forbidden", "Change your password before continuing", "PASSWORD_CHANGE_REQUIRED");
        }
    }
}
