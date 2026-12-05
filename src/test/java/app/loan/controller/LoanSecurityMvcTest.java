package app.loan.controller;

import app.LibraryApplication;
import app.auth.config.JwtConfiguration;
import app.auth.config.SecurityConfig;
import app.global.exception.GlobalExceptionHandler;
import app.loan.dto.BorrowerSummaryDTO;
import app.loan.dto.FineDTO;
import app.loan.dto.LoanResponseDTO;
import app.loan.entity.FineSettlement;
import app.loan.entity.LoanOutcome;
import app.loan.entity.LoanStatus;
import app.loan.service.LoanService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** MVC tests for stateless loan route authentication, role gates, and principal-derived ownership. */
@ActiveProfiles("test")
@WebMvcTest(LoanController.class)
@AutoConfigureMockMvc
@Import({SecurityConfig.class, JwtConfiguration.class, GlobalExceptionHandler.class,
        LoanSecurityMvcTest.MockBeans.class})
@ContextConfiguration(classes = LibraryApplication.class)
class LoanSecurityMvcTest {

    private static final String BORROWER_ID = "2025-4321";
    private static final Long BOOK_ID = 42L;
    private static final Long LOAN_ID = 81L;
    private static final LocalDateTime BORROWED_AT = LocalDateTime.of(2026, 10, 19, 10, 30);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private LoanService loanService;

    @TestConfiguration(proxyBeanMethods = false)
    static class MockBeans {

        /** Supplies the controller's service dependency without loading persistence. */
        @Bean
        LoanService loanService() {
            return mock(LoanService.class);
        }

        /** SecurityConfig builds the login AuthenticationManager from these two collaborators; mocks avoid persistence. */
        @Bean
        app.auth.service.LibroUserDetailsService libroUserDetailsService() {
            return mock(app.auth.service.LibroUserDetailsService.class);
        }

        /** Password encoder required by the AuthenticationManager bean; tokens here are mocked, so any encoder works. */
        @Bean
        org.springframework.security.crypto.password.PasswordEncoder passwordEncoder() {
            return new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4);
        }
    }

    /** Resets the service mock so every route test verifies only its own interactions. */
    @BeforeEach
    void resetLoanService() {
        reset(loanService);
    }

    /** Verifies students borrow using their authenticated principal rather than request data. */
    @Test
    void studentCanBorrowAndServiceReceivesAuthenticatedIdentity() throws Exception {
        when(loanService.borrow(BORROWER_ID, BOOK_ID)).thenReturn(loanResponse(LoanStatus.ACTIVE));

        mockMvc.perform(post("/app/loans/{bookId}", BOOK_ID)
                        .with(user(BORROWER_ID).roles("STUDENT"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.borrowerUniversityId").value(BORROWER_ID))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));

        verify(loanService).borrow(BORROWER_ID, BOOK_ID);
    }

    /** Verifies library assistants are denied checkout before the service is called. */
    @Test
    void assistantCannotBorrow() throws Exception {
        mockMvc.perform(post("/app/loans/{bookId}", BOOK_ID)
                        .with(user("2025-8765").roles("ADMINISTRATOR")))
                .andExpect(status().isForbidden());

        verifyNoInteractions(loanService);
    }

    /** Verifies faculty may return their own loan through the student/faculty route gate. */
    @Test
    void facultyCanReturnOwnLoan() throws Exception {
        when(loanService.returnLoan(BORROWER_ID, LOAN_ID)).thenReturn(loanResponse(LoanStatus.RETURNED));

        mockMvc.perform(put("/app/loans/{loanId}/return", LOAN_ID)
                        .with(user(BORROWER_ID).roles("FACULTY")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RETURNED"));

        verify(loanService).returnLoan(BORROWER_ID, LOAN_ID);
    }

    /** Verifies a student cannot invoke the staff-only lost-copy route. */
    @Test
    void studentCannotMarkLoanLost() throws Exception {
        mockMvc.perform(put("/app/loans/{loanId}/lost", LOAN_ID)
                        .with(user(BORROWER_ID).roles("STUDENT")))
                .andExpect(status().isForbidden());

        verifyNoInteractions(loanService);
    }

    /** Verifies assistants may submit an authorized lost-loan resolution. */
    @Test
    void assistantCanMarkLoanLost() throws Exception {
        when(loanService.markLost("2025-8765", LOAN_ID)).thenReturn(loanResponse(LoanStatus.LOST));

        mockMvc.perform(put("/app/loans/{loanId}/lost", LOAN_ID)
                        .with(user("2025-8765").roles("ADMINISTRATOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("LOST"));

        verify(loanService).markLost("2025-8765", LOAN_ID);
    }

    /** Verifies staff can request their own history and the caller ID comes from authentication. */
    @Test
    void authenticatedPatronCanReadOwnHistory() throws Exception {
        when(loanService.getMyHistory(org.mockito.ArgumentMatchers.eq(BORROWER_ID),
                org.mockito.ArgumentMatchers.any())).thenReturn(Page.empty());

        mockMvc.perform(get("/app/loans/me").with(user(BORROWER_ID).roles("STUDENT")))
                .andExpect(status().isOk());

        verify(loanService).getMyHistory(org.mockito.ArgumentMatchers.eq(BORROWER_ID),
                org.mockito.ArgumentMatchers.any());
    }

    /** Verifies anonymous users cannot access loan history. */
    @Test
    void anonymousCallerCannotReadLoanHistory() throws Exception {
        mockMvc.perform(get("/app/loans/me"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(loanService);
    }

    /** The chart routes are staff-only even though their paths share the loan prefix. */
    @Test
    void chartRoutesRequireStaffAndValidateWeeks() throws Exception {
        mockMvc.perform(get("/app/loans/activity"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/app/loans/activity").with(user(BORROWER_ID).roles("STUDENT")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/app/loans/top-titles").with(user(BORROWER_ID).roles("FACULTY")))
                .andExpect(status().isForbidden());
        when(loanService.activity("2025-8765", 12)).thenReturn(java.util.List.of());
        mockMvc.perform(get("/app/loans/activity").with(user("2025-8765").roles("ADMINISTRATOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
        verify(loanService).activity("2025-8765", 12);
    }

    /** Staff can list library-wide loans using the authenticated identity and query filters. */
    @Test
    void assistantCanListFilteredLoans() throws Exception {
        when(loanService.getStaffLoans(eq("2025-8765"), eq(LoanStatus.ACTIVE), eq(true),
                eq(BORROWER_ID), any(Pageable.class))).thenReturn(Page.empty());

        mockMvc.perform(get("/app/loans").with(user("2025-8765").roles("ADMINISTRATOR"))
                        .queryParam("status", "ACTIVE").queryParam("overdue", "true")
                        .queryParam("borrower", BORROWER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));

        verify(loanService).getStaffLoans(eq("2025-8765"), eq(LoanStatus.ACTIVE), eq(true),
                eq(BORROWER_ID), any(Pageable.class));
    }

    /** Patron tokens cannot reach the library-wide list service. */
    @Test
    void studentCannotListLibraryLoans() throws Exception {
        mockMvc.perform(get("/app/loans").with(user(BORROWER_ID).roles("STUDENT")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(loanService);
    }

    /** Borrowers read their own summary; the caller ID comes from the token. */
    @Test
    void borrowerCanReadOwnSummary() throws Exception {
        when(loanService.getBorrowerSummary(BORROWER_ID)).thenReturn(new BorrowerSummaryDTO(
                27, 2, 1, new BigDecimal("35.00"), "PHP", BORROWED_AT));

        mockMvc.perform(get("/app/loans/me/summary").with(user(BORROWER_ID).roles("FACULTY")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lifetimeBorrowedCount").value(27))
                .andExpect(jsonPath("$.data.balance").value(35.00))
                .andExpect(jsonPath("$.data.currency").value("PHP"));

        verify(loanService).getBorrowerSummary(BORROWER_ID);
    }

    /** Staff and anonymous callers never reach the borrower summary service. */
    @Test
    void summaryIsBorrowerOnly() throws Exception {
        mockMvc.perform(get("/app/loans/me/summary"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/app/loans/me/summary").with(user("2025-8765").roles("ADMINISTRATOR")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/app/loans/me/summary").with(user("2025-8766").roles("LIBRARIAN")))
                .andExpect(status().isForbidden());

        verifyNoInteractions(loanService);
    }

    /** Staff settle a fine with the settlement from the body and the identity from the token. */
    @Test
    void assistantCanSettleFine() throws Exception {
        LoanResponseDTO returned = loanResponse(LoanStatus.RETURNED);
        LoanResponseDTO settled = new LoanResponseDTO(returned.loanId(), returned.borrowerUniversityId(),
                returned.bookId(), returned.bookTitle(), returned.borrowedAt(), returned.dueAt(),
                returned.returnedAt(), returned.status(), false, null, null, LoanOutcome.RETURNED_LATE,
                new FineDTO(new BigDecimal("15.00"), true, FineSettlement.WAIVED));
        when(loanService.settleFine("2025-8765", LOAN_ID, FineSettlement.WAIVED)).thenReturn(settled);

        mockMvc.perform(put("/app/loans/{loanId}/fine/settle", LOAN_ID)
                        .with(user("2025-8765").roles("ADMINISTRATOR"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlement\":\"WAIVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fine.settled").value(true))
                .andExpect(jsonPath("$.data.fine.settlement").value("WAIVED"));

        verify(loanService).settleFine("2025-8765", LOAN_ID, FineSettlement.WAIVED);
    }

    /** Borrowers cannot settle fines, and a missing settlement is rejected before the service. */
    @Test
    void settleFineRequiresStaffAndASettlement() throws Exception {
        mockMvc.perform(put("/app/loans/{loanId}/fine/settle", LOAN_ID)
                        .with(user(BORROWER_ID).roles("STUDENT"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlement\":\"PAID\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/app/loans/{loanId}/fine/settle", LOAN_ID)
                        .with(user("2025-8765").roles("LIBRARIAN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(loanService);
    }

    /** Verifies header-only stateless requests do not require a CSRF token. */
    @Test
    void borrowDoesNotRequireCsrfToken() throws Exception {
        when(loanService.borrow(BORROWER_ID, BOOK_ID)).thenReturn(loanResponse(LoanStatus.ACTIVE));

        mockMvc.perform(post("/app/loans/{bookId}", BOOK_ID)
                        .with(user(BORROWER_ID).roles("STUDENT")))
                .andExpect(status().isCreated());

        verify(loanService).borrow(BORROWER_ID, BOOK_ID);
    }

    /** Creates a response value sufficient for asserting controller status and serialization. */
    private LoanResponseDTO loanResponse(LoanStatus status) {
        return new LoanResponseDTO(
                LOAN_ID,
                BORROWER_ID,
                BOOK_ID,
                "1984",
                BORROWED_AT,
                BORROWED_AT.plusDays(14),
                status == LoanStatus.RETURNED ? BORROWED_AT.plusDays(1) : null,
                status,
                false,
                status == LoanStatus.LOST ? BORROWED_AT.plusDays(1) : null,
                status == LoanStatus.LOST ? "2025-8765" : null,
                switch (status) {
                    case ACTIVE -> LoanOutcome.ON_LOAN;
                    case RETURNED -> LoanOutcome.RETURNED_ON_TIME;
                    case LOST -> LoanOutcome.LOST;
                },
                null);
    }
}
