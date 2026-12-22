package app.auth.web;

import app.LibraryApplication;
import app.auth.config.JwtConfiguration;
import app.auth.config.JwtProperties;
import app.auth.config.SecurityConfig;
import app.auth.service.AccountStateService;
import app.book.controller.BookController;
import app.book.service.BookService;
import app.global.exception.GlobalExceptionHandler;
import app.user.entity.User;
import app.user.entity.enums.UserRole;
import app.user.repository.UserRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Proves the account-state filter runs in the real security chain, before route authorization and controllers. */
@ActiveProfiles("test")
@WebMvcTest(BookController.class)
@AutoConfigureMockMvc
@Import({SecurityConfig.class, JwtConfiguration.class, GlobalExceptionHandler.class, AccountStateService.class,
        AccountStateFilterMvcTest.MockBeans.class})
@ContextConfiguration(classes = LibraryApplication.class)
class AccountStateFilterMvcTest {

    private static final String ID = "2025-4321";

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired BookService books;
    @Autowired JwtEncoder encoder;
    @Autowired JwtProperties properties;

    @TestConfiguration(proxyBeanMethods = false)
    static class MockBeans {
        @Bean UserRepository users() { return mock(UserRepository.class); }
        @Bean BookService books() { return mock(BookService.class); }
        @Bean app.auth.service.LibroUserDetailsService details() {
            return mock(app.auth.service.LibroUserDetailsService.class);
        }
        @Bean org.springframework.security.crypto.password.PasswordEncoder encoder() {
            return new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4);
        }
    }

    private User user;

    @BeforeEach
    void storedStudent() {
        reset(users, books);
        user = new User();
        user.setUniversityId(ID);
        user.setUserRole(UserRole.STUDENT);
        when(users.findByUniversityId(ID)).thenReturn(Optional.of(user));
        when(books.queryBooks(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(Page.empty());
    }

    /** Signs a real token the way AuthService does, issued at the given instant. */
    private String bearer(Instant issuedAt) {
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer(properties.issuer()).subject(ID)
                .audience(List.of(properties.audience())).claim("roles", List.of("STUDENT"))
                .issuedAt(issuedAt).expiresAt(issuedAt.plusSeconds(600)).build();
        return "Bearer " + encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    @Test
    void currentAccountReachesTheController() throws Exception {
        mvc.perform(get("/app/books/query").header("Authorization", bearer(Instant.now().minusSeconds(5))))
                .andExpect(status().isOk());
    }

    @Test
    void tokenIssuedBeforePasswordChangeIsRejected() throws Exception {
        // The token below carries no version claim (version 0); a change since then moved the account to 1.
        user.setPasswordVersion(1);
        mvc.perform(get("/app/books/query").header("Authorization", bearer(Instant.now().minusSeconds(60))))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer error=\"invalid_token\""));
        verifyNoInteractions(books);
    }

    @Test
    void deletedAccountTokenIsRejected() throws Exception {
        when(users.findByUniversityId(ID)).thenReturn(Optional.empty());
        mvc.perform(get("/app/books/query").header("Authorization", bearer(Instant.now().minusSeconds(5))))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(books);
    }

    @Test
    void requiredPasswordChangeBlocksOtherRoutes() throws Exception {
        user.setMustChangePassword(true);
        mvc.perform(get("/app/books/query").header("Authorization", bearer(Instant.now().minusSeconds(5))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"));
        verifyNoInteractions(books);
    }
}
