package app.global.exception;

import app.global.response.ErrorResponse;
import app.loan.exception.LoanConflictException;
import app.global.exception.ConflictException;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.core.PropertyReferenceException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Global exception handler for REST controllers.
 * <p>
 * Intercepts exceptions thrown across the application and converts them into
 * standardized {@link ErrorResponse} JSON objects with appropriate HTTP status codes.
 * </p>
 * <p>
 * Lombok's {@code @Slf4j} supplies the class-wide logger used for internal diagnostics.
 * </p>
 */
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    /**
     * Returns one generic response for an unknown account and an incorrect password.
     *
     * @param exception rejected credentials from Spring Security's authentication provider
     * @return HTTP 401 without disclosing whether the account exists
     */
    @ExceptionHandler({BadCredentialsException.class, UsernameNotFoundException.class})
    public ResponseEntity<ErrorResponse> handleInvalidLogin(Exception exception) {
        ErrorResponse error = new ErrorResponse(
                "Authentication failed", "University ID or password is incorrect", 401);
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error);
    }

    /**
     * Refuses a sign-in for a university ID with too many recent failures. The same 429 is returned whether or not the
     * ID belongs to an account, and {@code Retry-After} tells the client when to try again.
     *
     * @param ex the throttle decision with the seconds left
     * @return 429 with the standard error body and code {@code LOGIN_THROTTLED}
     */
    @ExceptionHandler(app.auth.exception.LoginThrottledException.class)
    public ResponseEntity<ErrorResponse> handleLoginThrottled(app.auth.exception.LoginThrottledException ex) {
        ErrorResponse error = new ErrorResponse("Too many requests",
                "Too many failed sign-in attempts for this account. Please try again later.", 429, Map.of(),
                "LOGIN_THROTTLED");
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(org.springframework.http.HttpHeaders.RETRY_AFTER, Long.toString(ex.getRetryAfterSeconds()))
                .body(error);
    }

    /**
     * Converts a service-layer authorization denial into a client-safe 403 response.
     *
     * @param ex the authorization failure
     * @return HTTP 403 without exposing account or security internals
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleAccessDenied(AccessDeniedException ex) {
        ErrorResponse error = new ErrorResponse("Forbidden", "You are not allowed to access this account", 403);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error);
    }

    /**
     * Converts a business conflict, including loan state and retained history, into HTTP 409.
     *
     * @param ex the client-safe loan conflict
     * @return a standardized conflict response
     */
    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<ErrorResponse> handleLoanConflict(ConflictException ex) {
        // Loan rules provide a safe explanation without exposing database constraints.
        String title = ex instanceof LoanConflictException ? "Loan conflict" : "Resource conflict";
        ErrorResponse error = new ErrorResponse(title, ex.getMessage(), 409, Map.of(), ex.getCode());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(error);
    }

    /**
     * Builds the backwards-compatible validation response used when no field map is available.
     *
     * @param message the client-safe validation summary
     * @return a validation error response with an empty {@code fieldErrors} map
     */
    private ErrorResponse buildValidationErrorResponse(String message) {
        return new ErrorResponse("Validation failed", message, 400);
    }

    /**
     * Builds a validation response containing both the legacy summary and structured field errors.
     *
     * @param message the combined client-safe validation summary
     * @param fieldErrors field or property-path names mapped to their messages
     * @return a structured HTTP 400 validation payload
     */
    private ErrorResponse buildValidationErrorResponse(String message, Map<String, String> fieldErrors) {
        return new ErrorResponse("Validation failed", message, 400, fieldErrors);
    }

    /**
     * Converts Spring MVC binding errors into a deterministic field-to-message map.
     *
     * Field errors use their request field name. Object-level errors use {@code _global}.
     * When multiple constraints target one field, their messages are joined rather than lost.
     * A {@link LinkedHashMap} preserves binding order in the generated response.
     *
     * @param bindingResult Spring's validation result for a request body
     * @return ordered field names mapped to client-safe validation messages
     */
    private Map<String, String> toFieldErrors(BindingResult bindingResult) {
        // Convert each Spring error to a public field key and message, merging duplicate keys.
        return bindingResult.getAllErrors().stream()
                .collect(Collectors.toMap(
                        error -> error instanceof FieldError fieldError ? fieldError.getField() : "_global",
                        error -> error.getDefaultMessage() == null ? "Validation failed" : error.getDefaultMessage(),
                        (first, next) -> first + "; " + next,
                        LinkedHashMap::new
                ));
    }

    /**
     * Converts Jakarta constraint violations into a deterministic field-to-message map.
     *
     * Property paths are sorted before collection so responses are stable across runs.
     * Violations without a property path are represented by {@code _global}; multiple
     * violations for one path are combined into one readable value.
     *
     * @param exception the service-layer constraint violation exception
     * @return ordered property paths mapped to client-safe validation messages
     */
    private Map<String, String> toFieldErrors(ConstraintViolationException exception) {
        // Sort property paths first so the fieldErrors JSON has predictable ordering.
        return exception.getConstraintViolations().stream()
                .sorted((first, second) -> String.valueOf(first.getPropertyPath())
                        .compareTo(String.valueOf(second.getPropertyPath())))
                .collect(Collectors.toMap(
                        violation -> {
                            // A missing path is a global error rather than a field error.
                            String propertyPath = violation.getPropertyPath() == null
                                    ? ""
                                    : violation.getPropertyPath().toString();
                            return propertyPath.isBlank()
                                    ? "_global"
                                    : propertyPath;
                        },
                        // Keep a safe fallback when a provider supplies no message.
                        violation -> violation.getMessage() == null
                                ? "Validation failed"
                                : violation.getMessage(),
                        // Preserve every message when several constraints share one field.
                        (first, next) -> first + "; " + next,
                        LinkedHashMap::new
                ));
    }

    /**
     * Handles business and input rules the services enforce (including {@code BookValidationException}).
     * <p>
     * Only {@link InvalidRequestException} is mapped to 400. A bare {@link IllegalArgumentException} from a library
     * is a programming error, so it falls through to {@link #handleEverythingElse(Exception)} and its message, which
     * may describe internals, is never returned to the client.
     * </p>
     *
     * @param ex the client-safe rule violation
     * @return HTTP 400 Bad Request with a validation error response
     */
    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<ErrorResponse> handleInvalidRequest(InvalidRequestException ex) {
        log.warn("Validation failed: {}", ex.getMessage());
        return ResponseEntity.badRequest().body(new ErrorResponse("Validation failed", ex.getMessage(),
                400, Map.of(), ex.getCode()));
    }

    /**
     * Handles every missing resource (books, users, loans) with one consistent 404 body.
     * <p>
     * The title comes from the subclass (for example "Book not found"); the detail is the client-safe message the
     * service supplied.
     * </p>
     *
     * @param ex the not-found failure raised by a service
     * @return HTTP 404 Not Found
     */
    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleResourceNotFound(ResourceNotFoundException ex) {
        log.warn("{} not found: {}", ex.getResourceName(), ex.getMessage());
        ErrorResponse error = new ErrorResponse(ex.getResourceName() + " not found", ex.getMessage(), 404);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error);
    }

    /**
     * Handles validation failures for {@code @Valid} annotated request bodies.
     * <p>
     * Aggregates validation messages while also preserving a field-to-message map.
     * </p>
     *
     * @param ex the exception containing the binding results
     * @return HTTP 400 Bad Request with structured validation errors
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationFailures(MethodArgumentNotValidException ex) {
        Map<String, String> fieldErrors = toFieldErrors(ex.getBindingResult());
        String allErrors = String.join(", ", fieldErrors.values());
        return ResponseEntity.badRequest().body(buildValidationErrorResponse(allErrors, fieldErrors));
    }

    /**
     * Handles entity or service-layer constraint violations.
     *
     * @param ex the exception containing Jakarta constraint violations
     * @return HTTP 400 with both summary and structured field-level errors
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleConstraintViolation(ConstraintViolationException ex) {
        Map<String, String> fieldErrors = toFieldErrors(ex);
        String allErrors = String.join(", ", fieldErrors.values());
        return ResponseEntity.badRequest().body(buildValidationErrorResponse(allErrors, fieldErrors));
    }


    /**
     * Handles {@link NumberFormatException} for invalid numeric arguments.
     *
     * @param ex the exception containing the invalid argument details
     * @return HTTP 400 Bad Request with a validation error response
     */
    @ExceptionHandler(NumberFormatException.class)
    public ResponseEntity<ErrorResponse> handleNumberFormat(NumberFormatException ex) {
        log.warn("Number format error: {}", ex.getMessage());
        ErrorResponse error = new ErrorResponse(
                "Invalid Number Format",
                "A numeric value has an invalid format",
                400
        );
        return ResponseEntity.badRequest().body(error);
    }

    /**
     * Handles malformed JSON in request bodies.
     *
     * @param ex the exception thrown when JSON cannot be parsed
     * @return HTTP 400 Bad Request with a clear JSON format error message
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleJsonParseError(HttpMessageNotReadableException ex) {
        // A body cut off by RequestBodyLimitFilter surfaces here as an unreadable message; report it as 413.
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof app.global.web.RequestBodyTooLargeException) {
                return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
                        .body(new ErrorResponse("Payload too large", "Request body is too large", 413));
            }
        }
        ErrorResponse error = new ErrorResponse("Processing Error", "Invalid JSON format in request body", 400);
        return ResponseEntity.badRequest().body(error);
    }

    /**
     * Handles requests to undefined endpoints.
     * <p>
     * Requires {@code spring.mvc.throw-exception-if-no-handler-found=true} and
     * {@code spring.web.resources.add-mappings=false} to be enabled.
     * </p>
     *
     * @param ex the exception containing the requested URL and HTTP method
     * @return HTTP 404 Not Found with the requested endpoint details
     */
    @ExceptionHandler(NoHandlerFoundException.class)
    public ResponseEntity<ErrorResponse> handleEndpointNotFound(NoHandlerFoundException ex) {
        ErrorResponse error = new ErrorResponse(
                "Endpoint not found",
                // Do not echo the requested URL back: it is attacker-controlled text with no value to the client.
                "No endpoint matches this request",
                404
        );
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error);
    }

    /**
     * Handles unsupported HTTP methods for a given endpoint.
     *
     * @param ex the exception containing the unsupported method and supported alternatives
     * @return HTTP 405 Method Not Allowed with the list of supported methods
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex) {
        ErrorResponse error = new ErrorResponse(
                "Method not allowed",
                "This method is not supported for this endpoint",
                405
        );
        // The standard Allow header still tells a legitimate client which methods exist.
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).headers(ex.getHeaders()).body(error);
    }

    /**
     * Handles generic data access errors (e.g., SQL exceptions, connection issues).
     * <p>
     * Returns a generic error message to the client to avoid exposing internal database details.
     * </p>
     *
     * @param ex the data access exception
     * @return HTTP 500 Internal Server Error with a generic database error message
     */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ErrorResponse> handleDataAccessError(DataAccessException ex) {
        log.error("Data Access error occurred", ex);
        ErrorResponse error = new ErrorResponse("DataAccess error",
                "An unexpected error occurred while trying to access the database", 500);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(error);
    }

    /**
     * Handles data integrity violations (e.g., foreign key or unique constraint breaches).
     * <p>
     * Returns a generic message to prevent leaking sensitive database structure information.
     * </p>
     *
     * @param ex the integrity violation exception
     * @return HTTP 409 Conflict indicating the operation violates a database constraint
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleDataIntegrityViolation(DataIntegrityViolationException ex) {
        log.warn("Data integrity violation", ex);
        ErrorResponse error = new ErrorResponse("Data integrity violation",
                "The operation would violate a database constraint", 409);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(error);
    }

    /**
     * Handles a sort or query that references a property the entity does not have.
     * <p>
     * Services allowlist sort fields, so reaching this handler is unusual. The exception message names internal
     * entity properties, so it is logged rather than returned.
     * </p>
     *
     * @param ex the property reference exception
     * @return HTTP 400 Bad Request with a generic message
     */
    @ExceptionHandler(PropertyReferenceException.class)
    public ResponseEntity<ErrorResponse> handlePropertyReference(PropertyReferenceException ex) {
        log.warn("Property reference error: {}", ex.getMessage());
        ErrorResponse error = new ErrorResponse("Property reference error", "Unsupported sort or filter property", 400);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
    }

    /**
     * Handles mismatches between request parameter types and expected method parameters.
     *
     * @param ex the exception containing the invalid value and parameter name
     * @return HTTP 400 Bad Request indicating the invalid parameter value
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        // Name the parameter but do not echo the submitted value back.
        String message = String.format("Invalid value for parameter '%s'", ex.getName());
        ErrorResponse error = new ErrorResponse("Invalid parameter", message, 400);
        return ResponseEntity.badRequest().body(error);
    }

    /**
     * Keeps Spring MVC's own client-error exceptions at their native 4xx status.
     * <p>
     * Without this, the catch-all below would report ordinary client mistakes (missing parameter, wrong
     * content type, unknown path) as HTTP 500 and log a stack trace for each. All of these exceptions implement
     * Spring's {@link org.springframework.web.ErrorResponse}, which supplies the status and any required headers
     * (for example {@code Accept} on a 415). Only the generic reason phrase is returned to the client.
     * </p>
     *
     * @param ex a framework exception that carries its own HTTP status
     * @return the framework's status with the standard error body
     */
    @ExceptionHandler({
            MissingServletRequestParameterException.class,
            MissingPathVariableException.class,
            HttpMediaTypeNotSupportedException.class,
            HttpMediaTypeNotAcceptableException.class,
            NoResourceFoundException.class
    })
    public ResponseEntity<ErrorResponse> handleFrameworkClientError(Exception ex) {
        org.springframework.web.ErrorResponse framework = (org.springframework.web.ErrorResponse) ex;
        HttpStatus status = HttpStatus.valueOf(framework.getStatusCode().value());
        // Warn without a stack trace: these are caller mistakes, not server faults.
        log.warn("Client error {}: {}", status.value(), ex.getClass().getSimpleName());
        String details = ex instanceof MissingServletRequestParameterException missing
                ? "Required parameter '" + missing.getParameterName() + "' is missing"
                : status.getReasonPhrase();
        return ResponseEntity.status(status)
                .headers(framework.getHeaders())
                .body(new ErrorResponse(status.getReasonPhrase(), details, status.value()));
    }

    /**
     * Fallback handler for any unhandled exception not caught by more specific handlers.
     * <p>
     * Logs the full stack trace internally for debugging and returns a generic message to the client.
     * </p>
     *
     * @param ex the unhandled exception
     * @return HTTP 500 Internal Server Error with a generic message
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleEverythingElse(Exception ex) {
        log.error("Unexpected error occurred", ex);
        ErrorResponse error = new ErrorResponse("Internal server error", "Internal server malfunctioned.", 500);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(error);
    }
}
