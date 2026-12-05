package app.loan.controller;

import app.global.openapi.ErrorApiResponse;
import app.global.response.ApiResponse;
import app.loan.dto.BorrowerSummaryDTO;
import app.loan.dto.FineSettlementRequestDTO;
import app.loan.dto.LoanResponseDTO;
import app.loan.dto.WeeklyLoanActivityDTO;
import app.loan.dto.TopTitleDTO;
import java.util.List;
import app.loan.entity.LoanStatus;
import app.loan.service.LoanService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.Parameters;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoints for borrowing, returning, loss resolution, and loan history.
 */
@RestController
@RequestMapping("/app/loans")
@Tag(name = "Loans", description = "Borrowing, returns, lost-copy resolution, and loan history")
public class LoanController {

    /** Shared public page/sort contract for both loan-history routes. */
    private static final String HISTORY_PAGINATION_DESCRIPTION =
            "Page numbers are zero-based; page size defaults to 12 and is capped at 100. "
                    + "Allowed sort fields are id, borrowedAt, dueAt, returnedAt, and status; directions are asc or desc. "
                    + "Without a requested sort, results use borrowedAt descending then id descending. "
                    + "For a supplied sort, id descending is appended only when id is not already included.";

    private final LoanService loanService;

    /**
     * Creates the loan controller.
     *
     * @param loanService loan business operations
     */
    public LoanController(LoanService loanService) {
        this.loanService = loanService;
    }

    /** Supplies weekly checkout and return counts to the staff dashboard. */
    @GetMapping("/activity")
    @Operation(summary = "Get weekly loan activity", description = "Manila weeks start Monday; missing weeks have zero counts. Staff scope matches the loan directory.")
    @ErrorApiResponse(responseCode = "400", description = "weeks must be between 1 and 52")
    public ResponseEntity<ApiResponse<List<WeeklyLoanActivityDTO>>> activity(
            @Parameter(description = "Number of Monday-start weeks, 1 to 52.", example = "12")
            @RequestParam(defaultValue = "12") int weeks, Authentication authentication) {
        return ResponseEntity.ok(ApiResponse.ok(loanService.activity(authentication.getName(), weeks)));
    }

    /** Supplies the most borrowed title and author groups to the staff dashboard. */
    @GetMapping("/top-titles")
    @Operation(summary = "Get most borrowed titles", description = "Counts checkouts in a rolling Manila-time window; ties sort by title and author. Staff scope matches the loan directory.")
    @ErrorApiResponse(responseCode = "400", description = "days must be 1-365 and limit must be 1-10")
    public ResponseEntity<ApiResponse<List<TopTitleDTO>>> topTitles(
            @Parameter(description = "Rolling lookback in days, 1 to 365.", example = "90")
            @RequestParam(defaultValue = "90") int days,
            @Parameter(description = "Maximum title groups, 1 to 10.", example = "5")
            @RequestParam(defaultValue = "5") int limit,
            Authentication authentication) {
        return ResponseEntity.ok(ApiResponse.ok(loanService.topTitles(authentication.getName(), days, limit)));
    }

    /**
     * Starts a loan for the authenticated student or faculty member.
     *
     * @param bookId physical copy identifier from the route
     * @param authentication authenticated caller supplied by Spring Security
     * @return HTTP 201 with the new loan response
     */
    @PostMapping("/{bookId}")
    @Operation(summary = "Borrow a book copy",
            description = "Students and faculty may borrow an in-collection physical copy. Borrowing is blocked when the caller has an overdue loan or already has three active loans. Due time is 14 calendar days after checkout in Asia/Manila local time.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "Copy borrowed")
    @ErrorApiResponse(responseCode = "403", description = "Only students and faculty may borrow")
    @ErrorApiResponse(responseCode = "404", description = "Book copy not found")
    @ErrorApiResponse(responseCode = "409", description = "Copy is already borrowed or lost, or borrower cannot borrow yet")
    public ResponseEntity<ApiResponse<LoanResponseDTO>> borrow(
            @Parameter(description = "Identifier of one physical book copy.", example = "42")
            @PathVariable Long bookId,
            Authentication authentication
    ) {
        // Borrower identity comes from the authenticated principal, never from a request body.
        LoanResponseDTO loan = loanService.borrow(authentication.getName(), bookId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new ApiResponse<>(true, "Book borrowed successfully", loan));
    }

    /**
     * Records the return of the caller's active loan.
     *
     * @param loanId loan identifier from the route
     * @param authentication authenticated caller supplied by Spring Security
     * @return HTTP 200 with the returned loan response
     */
    @PutMapping("/{loanId}/return")
    @Operation(summary = "Return a borrowed book",
            description = "A student or faculty member can return only their own active loan. The returned event remains in history.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Copy returned")
    @ErrorApiResponse(responseCode = "403", description = "Only students and faculty may return loans")
    @ErrorApiResponse(responseCode = "404", description = "Loan not found or not owned by caller")
    @ErrorApiResponse(responseCode = "409", description = "Loan is already returned or marked lost")
    public ResponseEntity<ApiResponse<LoanResponseDTO>> returnLoan(
            @PathVariable Long loanId,
            Authentication authentication
    ) {
        // Pass the authenticated identity so the service can enforce loan ownership.
        LoanResponseDTO loan = loanService.returnLoan(authentication.getName(), loanId);
        return ResponseEntity.ok(new ApiResponse<>(true, "Book returned", loan));
    }

    /**
     * Marks an active patron loan and its physical copy as lost.
     *
     * @param loanId loan identifier from the route
     * @param authentication authenticated librarian or library assistant
     * @return HTTP 200 with the loss resolution and staff audit data
     */
    @PutMapping("/{loanId}/lost")
    @Operation(summary = "Mark a loan as lost",
            description = "Library assistants may resolve student/faculty loans as lost. Librarians may also resolve library-assistant loans. The physical copy becomes unavailable, and the loan remains in history with the staff member and time recorded.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Loan marked lost")
    @ErrorApiResponse(responseCode = "403", description = "Caller cannot resolve this patron's loan")
    @ErrorApiResponse(responseCode = "404", description = "Loan not found")
    @ErrorApiResponse(responseCode = "409", description = "Loan is no longer active")
    public ResponseEntity<ApiResponse<LoanResponseDTO>> markLost(
            @PathVariable Long loanId,
            Authentication authentication
    ) {
        // The authenticated staff account is recorded as the resolver by the service.
        LoanResponseDTO loan = loanService.markLost(authentication.getName(), loanId);
        return ResponseEntity.ok(new ApiResponse<>(true, "Loan marked lost", loan));
    }

    /**
     * Records that a closed loan's whole fine was paid or waived.
     *
     * @param loanId loan identifier from the route
     * @param request whether the fine was paid or waived
     * @param authentication authenticated librarian or library assistant
     * @return HTTP 200 with the loan and its settled fine
     */
    @PutMapping("/{loanId}/fine/settle")
    @Operation(summary = "Settle a loan's fine",
            description = "Library assistants may settle student/faculty fines; librarians may also settle library-assistant fines. "
                    + "The whole fine is recorded as PAID or WAIVED and stops counting toward the borrower's balance. "
                    + "Only a returned or lost loan with a positive fine can be settled.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Fine settled")
    @ErrorApiResponse(responseCode = "400", description = "Missing or unknown settlement")
    @ErrorApiResponse(responseCode = "403", description = "Caller cannot settle this patron's fine")
    @ErrorApiResponse(responseCode = "404", description = "Loan not found")
    @ErrorApiResponse(responseCode = "409", description = "Loan has no fine to settle (FINE_NOT_SETTLEABLE) or it is already settled (FINE_ALREADY_SETTLED)")
    public ResponseEntity<ApiResponse<LoanResponseDTO>> settleFine(
            @PathVariable Long loanId,
            @Valid @RequestBody FineSettlementRequestDTO request,
            Authentication authentication
    ) {
        // The service records the authenticated staff account as the settler.
        LoanResponseDTO loan = loanService.settleFine(authentication.getName(), loanId, request.settlement());
        return ResponseEntity.ok(new ApiResponse<>(true, "Fine settled", loan));
    }

    /**
     * Returns the authenticated borrower's dashboard totals.
     *
     * @param authentication authenticated student or faculty borrower
     * @return HTTP 200 with lifetime and current counts and the PHP balance
     */
    @GetMapping("/me/summary")
    @Operation(summary = "View my borrowing summary",
            description = "Students and faculty only. Returns the lifetime number of loans, current and overdue loan counts, "
                    + "and the unsettled fine balance in PHP, including fines still accruing on overdue loans.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Borrower summary", useReturnTypeSchema = true)
    @ErrorApiResponse(responseCode = "403", description = "Only students and faculty have a borrowing summary")
    public ResponseEntity<ApiResponse<BorrowerSummaryDTO>> mySummary(Authentication authentication) {
        // Identity comes from the token, never from a request parameter.
        return ResponseEntity.ok(ApiResponse.ok(loanService.getBorrowerSummary(authentication.getName())));
    }

    /**
     * Lists the authenticated caller's own loan history.
     *
     * @param pageable requested page and size
     * @param authentication authenticated caller supplied by Spring Security
     * @return the caller's page of active and historical loans
     */
    @GetMapping("/me")
    @Operation(summary = "View my loan history",
            description = "Returns active, returned, and lost loans for the authenticated caller. "
                    + HISTORY_PAGINATION_DESCRIPTION + " Overdue, outcome, and an active loan's fine are calculated at request time.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Own loan-history page", useReturnTypeSchema = true)
    @ErrorApiResponse(responseCode = "400", description = "Unsupported sort property")
    public ResponseEntity<ApiResponse<Page<LoanResponseDTO>>> myHistory(
            @ParameterObject @PageableDefault(size = 12, sort = {"borrowedAt", "id"}, direction = org.springframework.data.domain.Sort.Direction.DESC)
            Pageable pageable,
            Authentication authentication
    ) {
        // Use the caller principal so clients cannot select another account's own-history query.
        return ResponseEntity.ok(ApiResponse.ok(loanService.getMyHistory(authentication.getName(), pageable)));
    }

    /** Lists role-scoped loans across all borrowers for library staff. */
    @GetMapping
    @Operation(summary = "List library loans",
            description = "Library assistants see student and faculty loans; librarians also see assistant loans. "
                    + "Filter by status, borrower university ID, or overdue=true (active loans past due now in Asia/Manila). "
                    + HISTORY_PAGINATION_DESCRIPTION)
    @Parameters({
            @Parameter(name = "page", description = "Zero-based page index; default 0.",
                    schema = @Schema(type = "integer", defaultValue = "0")),
            @Parameter(name = "size", description = "Page size; default 12, maximum 100.",
                    schema = @Schema(type = "integer", defaultValue = "12", maximum = "100")),
            @Parameter(name = "sort", description = "property,direction; properties: id, borrowedAt, dueAt, returnedAt, status. Direction: asc or desc.",
                    example = "borrowedAt,desc")
    })
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Authorized loan page", useReturnTypeSchema = true)
    @ErrorApiResponse(responseCode = "401", description = "Bearer token is missing or invalid")
    @ErrorApiResponse(responseCode = "400", description = "Invalid filter or unsupported sort property")
    @ErrorApiResponse(responseCode = "403", description = "Only authorized library staff may list these loans")
    @ErrorApiResponse(responseCode = "404", description = "Borrower account not found")
    public ResponseEntity<ApiResponse<Page<LoanResponseDTO>>> staffLoans(
            @RequestParam(required = false) LoanStatus status,
            @RequestParam(defaultValue = "false") boolean overdue,
            @Parameter(description = "Borrower university ID in ####-#### format.", example = "2025-4321")
            @RequestParam(required = false) String borrower,
            @ParameterObject @PageableDefault(size = 12, sort = {"borrowedAt", "id"},
                    direction = org.springframework.data.domain.Sort.Direction.DESC) Pageable pageable,
            Authentication authentication
    ) {
        // The service derives the staff scope from the stored account before querying any loans.
        return ResponseEntity.ok(ApiResponse.ok(loanService.getStaffLoans(
                authentication.getName(), status, overdue, borrower, pageable)));
    }

    /**
     * Lists one patron's loan history for an authorized library staff member.
     *
     * @param universityId target patron university ID
     * @param pageable requested page and size
     * @param authentication authenticated staff caller supplied by Spring Security
     * @return the target patron's authorized loan-history page
     */
    @GetMapping("/users/{universityId}")
    @Operation(summary = "View a patron's loan history",
            description = "Library assistants may view student/faculty histories. "
                    + "Librarians may also view library-assistant histories. Neither staff role may view another librarian's history. "
                    + HISTORY_PAGINATION_DESCRIPTION)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Authorized patron loan-history page", useReturnTypeSchema = true)
    @ErrorApiResponse(responseCode = "403", description = "Caller cannot view this patron's history")
    @ErrorApiResponse(responseCode = "404", description = "Patron account not found")
    @ErrorApiResponse(responseCode = "400", description = "Unsupported sort property")
    public ResponseEntity<ApiResponse<Page<LoanResponseDTO>>> patronHistory(
            @Parameter(description = "University ID of the patron whose history is requested.", example = "2025-4321")
            @PathVariable String universityId,
            @ParameterObject @PageableDefault(size = 12, sort = {"borrowedAt", "id"}, direction = org.springframework.data.domain.Sort.Direction.DESC)
            Pageable pageable,
            Authentication authentication
    ) {
        // The service checks both the staff role and the target patron role.
        return ResponseEntity.ok(ApiResponse.ok(loanService.getPatronHistory(
                authentication.getName(), universityId, pageable)));
    }
}
