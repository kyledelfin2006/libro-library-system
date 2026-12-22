package app.auth.config;

import app.auth.service.LibroUserDetailsService;
import app.auth.web.JsonSecurityErrorHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(CorsProperties.class)
public class SecurityConfig {

    /**
     * Exposes the existing university-ID lookup and BCrypt check for the login endpoint.
     *
     * @param userDetailsService the repository-backed account lookup
     * @param passwordEncoder the existing BCrypt password encoder
     * @return the manager used by {@code AuthService}
     */
    @Bean
    public AuthenticationManager authenticationManager(
            LibroUserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder) {

        // set provider as Dao, then assign userdetailservice
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);

        // provider sets the password encoder
        provider.setPasswordEncoder(passwordEncoder);

        // return the provider
        return new ProviderManager(provider);

    }

    /**
     * Allows browser requests only from configured UI origins while keeping Bearer-only auth cookie-free.
     * Wildcard origins are rejected by {@link CorsProperties}; no origin is allowed when the setting is blank.
     *
     * @param properties exact origins configured for the browser UI
     * @return the CORS policy applied before the authentication filter rejects preflight requests
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(CorsProperties properties) {
        CorsConfiguration configuration = new CorsConfiguration();

        // Exact origins keep untrusted websites from making browser requests with the user's credentials.
        configuration.setAllowedOrigins(properties.origins());
        // Permit only API methods the UI uses, including unauthenticated OPTIONS preflights.
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        // Bearer tokens are sent explicitly; cookies and other ambient headers are not part of this API.
        configuration.setAllowedHeaders(List.of(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE));
        // Let the UI inspect the retry delay returned by the public-route limiter.
        configuration.setExposedHeaders(List.of("Retry-After"));
        // The stateless API does not use cookies or credentialed cross-origin requests.
        configuration.setAllowCredentials(false);
        // Cache successful browser preflights for one hour to avoid repeating OPTIONS calls.
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    /**
     * Applies stateless Bearer authentication and the current route-role rules.
     *
     * @param http Spring Security HTTP configuration
     * @param jwtAuthenticationConverter maps the validated Libro role claim
     * @param apiDocsEnabled whether the public OpenAPI document and Swagger UI routes are permitted
     * @param configuredManagementPort the private Actuator port; a non-positive value, or one equal to the application
     *                                 port, keeps the Actuator paths protected
     * @param serverPort the application port
     * @param accountStateService checks each token against its stored account; absent only in test slices that do
     *                            not load the user repository
     * @return the configured filter chain
     * @throws Exception if the security chain cannot be built
     */
    @Bean
    public SecurityFilterChain filterChain(
            HttpSecurity http,
            JwtAuthenticationConverter jwtAuthenticationConverter,
            @Value("${libro.api-docs.enabled:false}") boolean apiDocsEnabled,
            @Value("${management.server.port:-1}") int configuredManagementPort,
            @Value("${server.port:8080}") int serverPort,
            org.springframework.beans.factory.ObjectProvider<app.auth.service.AccountStateService> accountStateService)
            throws Exception {
        // A management port equal to the application port is not private, so the open scrape rule is switched off and
        // the Actuator paths stay protected like every other route.
        int managementPort = configuredManagementPort == serverPort ? -1 : configuredManagementPort;
        http
                // CORS must handle browser preflights before stateless Bearer authentication.
                .cors(Customizer.withDefaults())
                // Credentials are accepted only from the explicit Authorization header.
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(SecurityConfig::configureResponseHeaders)
                .authorizeHttpRequests(auth -> {
                    // A browser cannot attach a Bearer header to a page load, so the docs are either fully public
                    // (flag on) or not served at all (flag off, springdoc disabled and no permit rule).
                    if (apiDocsEnabled) {
                        auth.requestMatchers(HttpMethod.GET, "/v3/api-docs", "/v3/api-docs/**",
                                "/swagger-ui.html", "/swagger-ui/**").permitAll();
                    }
                    auth
                        // Prometheus scrapes the Actuator endpoints with no credentials. They are open only on the private
                        // management port, which deployment never publishes; the same paths on the public port stay protected.
                        .requestMatchers(request -> isPrivateManagementRequest(request, managementPort)).permitAll()
                        // Liveness/readiness probes are public; all other Actuator endpoints live on the private management port.
                        .requestMatchers(HttpMethod.GET, "/livez", "/readyz").permitAll()
                        .requestMatchers(HttpMethod.POST, "/app/users/signup", "/app/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/app/users/faculty").hasRole("LIBRARIAN")
                        .requestMatchers(HttpMethod.POST, "/app/users/administrators").hasRole("LIBRARIAN")

                        .requestMatchers(HttpMethod.GET, "/app/users").hasAnyRole("ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.GET, "/app/users/**")
                        .hasAnyRole("STUDENT", "FACULTY", "ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.PATCH, "/app/users/**")
                        .hasAnyRole("STUDENT", "FACULTY", "ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.PUT, "/app/users/*/password/reset")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.PUT, "/app/users/**")
                        .hasAnyRole("STUDENT", "FACULTY", "ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.DELETE, "/app/users/**")
                        .hasAnyRole("STUDENT", "FACULTY", "ADMINISTRATOR", "LIBRARIAN")

                        // Borrowers are students/faculty; administrators are library assistants.
                        .requestMatchers(HttpMethod.POST, "/app/loans/**")
                        .hasAnyRole("STUDENT", "FACULTY")
                        .requestMatchers(HttpMethod.PUT, "/app/loans/*/return")
                        .hasAnyRole("STUDENT", "FACULTY")
                        .requestMatchers(HttpMethod.PUT, "/app/loans/*/lost", "/app/loans/*/fine/settle")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")
                        // The borrowing summary and fine balance belong to borrowers only.
                        .requestMatchers(HttpMethod.GET, "/app/loans/me/summary")
                        .hasAnyRole("STUDENT", "FACULTY")
                        .requestMatchers(HttpMethod.GET, "/app/loans/me")
                        .hasAnyRole("STUDENT", "FACULTY", "ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.GET, "/app/loans")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.GET, "/app/loans/users/**")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.GET, "/app/info", "/app/audit", "/app/loans/activity", "/app/loans/top-titles")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")

                        .requestMatchers(HttpMethod.GET, "/app/books/**")
                        .hasAnyRole("STUDENT", "FACULTY", "ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.POST, "/app/books/**")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.PUT, "/app/books/**")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.PATCH, "/app/books/**")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")
                        .requestMatchers(HttpMethod.DELETE, "/app/books/**")
                        .hasAnyRole("ADMINISTRATOR", "LIBRARIAN")

                        .anyRequest().authenticated();
                })
                // Filter-chain 401/403 happen before MVC, so they need their own standard JSON body.
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(new JsonSecurityErrorHandler())
                        .accessDeniedHandler(new JsonSecurityErrorHandler()))
                .oauth2ResourceServer(oauth2 -> oauth2
                        .authenticationEntryPoint(new JsonSecurityErrorHandler())
                        .accessDeniedHandler(new JsonSecurityErrorHandler())
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter)));
        // After the signature check, confirm the account still exists, keeps the token's role, has not changed its
        // password since the token was issued, and is not waiting on a required password change.
        accountStateService.ifAvailable(service -> http.addFilterAfter(
                new app.auth.web.AccountStateFilter(service),
                org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter.class));
        return http.build();
    }

    /**
     * Adds baseline browser-hardening headers to every API response, so they do not depend on the reverse proxy.
     * <p>
     * Spring already sends {@code X-Content-Type-Options: nosniff} and cache-control defaults. This adds a CSP that
     * forbids loading or framing anything from an API response (it only ever returns JSON), a no-referrer policy, and
     * a Permissions-Policy that disables powerful browser features. HSTS stays with the TLS proxy, which owns the
     * certificate. The CSP skips the Swagger UI pages only, because they are HTML that needs their own scripts and
     * styles; those routes exist only when the API docs are enabled (local and demo use).
     * </p>
     *
     * @param headers the header configuration to extend
     */
    private static void configureResponseHeaders(
            org.springframework.security.config.annotation.web.configurers.HeadersConfigurer<HttpSecurity> headers) {
        // A JSON response never needs to run script, load resources, or be embedded in a frame.
        org.springframework.security.web.util.matcher.RequestMatcher swaggerPages =
                new org.springframework.security.web.util.matcher.OrRequestMatcher(
                        org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
                                .withDefaults().matcher("/swagger-ui.html"),
                        org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
                                .withDefaults().matcher("/swagger-ui/**"));
        headers.addHeaderWriter(new org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter(
                new org.springframework.security.web.util.matcher.NegatedRequestMatcher(swaggerPages),
                new org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter(
                        "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")));
        // Never leak the API URL to another site through the Referer header.
        headers.referrerPolicy(referrer -> referrer
                .policy(org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER));
        // The API needs none of these browser capabilities, so deny them outright.
        headers.permissionsPolicyHeader(permissions -> permissions
                .policy("camera=(), microphone=(), geolocation=(), payment=(), usb=()"));
    }

    /**
     * Tells whether a request is a GET for the Prometheus scrape or health endpoints on the private management port.
     * The local port is the port the server accepted the connection on, so a client cannot spoof it with a header, and
     * it is not the published port: inside the container the management server always listens on its own port.
     *
     * @param request the incoming request
     * @param managementPort the configured management port, or a non-positive value when none is separate
     * @return true only for those read-only endpoints on that port
     */
    private static boolean isPrivateManagementRequest(jakarta.servlet.http.HttpServletRequest request, int managementPort) {
        if (managementPort <= 0 || request.getLocalPort() != managementPort || !"GET".equals(request.getMethod())) {
            return false;
        }
        String path = request.getRequestURI();
        return "/actuator/prometheus".equals(path) || "/actuator/health".equals(path) || path.startsWith("/actuator/health/");
    }
}
