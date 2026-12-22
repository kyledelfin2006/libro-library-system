package app.user.service;

import app.global.exception.InvalidRequestException;
import app.audit.entity.AuditAction;
import app.audit.entity.AuditEntityType;
import app.audit.service.AuditService;
import app.user.dto.UserCreateRequestDTO;
import app.user.dto.UserPatchRequestDTO;
import app.user.dto.UserReplaceRequestDTO;
import app.user.dto.UserResponseDTO;
import app.user.dto.PasswordChangeRequestDTO;
import app.user.dto.PasswordResetRequestDTO;
import io.micrometer.core.instrument.MeterRegistry;
import app.user.entity.User;
import app.user.entity.enums.UserCourse;
import app.user.entity.enums.UserRole;
import app.user.exception.DemoAccountLockedException;
import app.user.exception.UserNotFoundException;
import app.user.mapper.UserMapper;
import app.user.repository.UserRepository;
import app.user.validation.PasswordPolicy;
import org.springframework.transaction.annotation.Transactional;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/**
 * Coordinates user business rules, persistence, password hashing, and DTO
 * conversion.
 *
 * <p>This service is the boundary between the user feature's controller and
 * repository. Controllers pass request DTOs to this class and receive
 * response DTOs rather than JPA entities.</p>
 * <p>Who may act on which account is decided by {@link UserAccessPolicy}; this class
 * loads the target, asks the policy, and then applies the change. Reads default to a
 * read-only transaction; writes override it with {@code @Transactional}.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserService {

    private static final Set<String> SORTABLE_USER_FIELDS = Set.of(
            "universityId", "firstName", "lastName", "middleInitial", "email", "userRole", "userCourse", "major"
    );

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final UserMapper userMapper;
    private final Validator validator;
    /** Owner and role rules for account access; see {@link UserAccessPolicy}. */
    private final UserAccessPolicy accessPolicy;
    private final MeterRegistry meterRegistry;
    /** Records account changes in the caller's transaction; a required collaborator, never optional. */
    private final AuditService audit;
    private final DemoAccountPolicy demoAccounts;

    /**
     * Validates and persists a new user.
     *
     * <p>The supplied password is encoded before persistence. The
     * raw password is never assigned to the entity or returned to the caller.
     * University IDs and email addresses are trimmed before duplicate checks
     * and storage.</p>
     *
     * @param request the user creation request
     * @return the saved user without password data
     * @throws InvalidRequestException if the request or a business rule is invalid
     */
    @Transactional
    public UserResponseDTO createUser(UserCreateRequestDTO request) {
        return createUserWithRole(request, UserRole.STUDENT);
    }

    /**
     * Creates a school faculty account. Only the librarian may create faculty accounts.
     *
     * @param request faculty account data; the requested role is ignored
     * @param authorities roles granted to the authenticated caller
     * @return the created faculty profile without password data
     * @throws AccessDeniedException if the caller is not a librarian
     */
    @Transactional
    public UserResponseDTO createFaculty(
            UserCreateRequestDTO request,
            Collection<? extends GrantedAuthority> authorities
    ) {
        accessPolicy.requireLibrarian(authorities);
        return createUserWithRole(request, UserRole.FACULTY);
    }

    /**
     * Creates a library assistant account. Only the librarian may create administrators.
     *
     * @param request library assistant account data; the requested role is ignored
     * @param authorities roles granted to the authenticated caller
     * @return the created public profile without password data
     * @throws AccessDeniedException if the caller is not a librarian
     */
    @Transactional
    public UserResponseDTO createAdministrator(
            UserCreateRequestDTO request,
            Collection<? extends GrantedAuthority> authorities
    ) {
        accessPolicy.requireLibrarian(authorities);
        return createUserWithRole(request, UserRole.ADMINISTRATOR);
    }

    /**
     * Validates, normalizes, hashes, and stores an account with the service-selected role.
     *
     * @param request account details supplied by the caller
     * @param role role selected by this service method, never trusted from the request body
     * @return the saved public profile without password data
     */
    private UserResponseDTO createUserWithRole(UserCreateRequestDTO request, UserRole role) {
        if (request == null) {
            throw new InvalidRequestException("User request cannot be null");
        }

        // validate request
        validateRequest(request);

        // normalize / validate university id
        String universityId = normalizeAndValidateUniversityId(request.getUniversityId());

        // normalize / valid email
        String email = normalizeAndValidateEmail(request.getEmail());

        // normalize / validate required values
        validateRequiredValue(request.getPassword(), "Password");

        // Character count does not bound multibyte passwords to BCrypt's 72-byte input limit.
        if (!PasswordPolicy.isWithinBcryptByteLimit(request.getPassword())) {
            throw new InvalidRequestException("Password must not exceed 72 UTF-8 bytes");
        }

        // One message for either duplicate, so the public signup route does not say which identifier is registered.
        if (userRepository.existsByUniversityId(universityId) || userRepository.existsByEmailIgnoreCase(email)) {
            throw new InvalidRequestException("An account with this university ID or email already exists",
                    "ACCOUNT_ALREADY_EXISTS");
        }

        // enforces the relationship between role, course, and IT major
        validateAcademicRules(request, role);

        // Refuse composition-valid but guessable passwords, including ones built from this account's ID or email.
        rejectWeakPassword(request.getPassword(), universityId, email);

        // encodes password using bcrypt
        String encodedPasswordHash = passwordEncoder.encode(request.getPassword());
        User user = userMapper.toEntity(request, encodedPasswordHash);
        user.setUserRole(role);
        if (role != UserRole.STUDENT) {
            user.setUserCourse(null);
            user.setMajor(null);
            // A librarian chose this initial password, so the owner must replace it at first sign-in.
            user.setMustChangePassword(true);
        }

        // persist the normalized values, not the original client input.
        user.setUniversityId(universityId);
        user.setEmail(email);

        // save user
        User savedUser = userRepository.save(user);
        audit.record(AuditAction.ACCOUNT_CREATED, AuditEntityType.USER, savedUser.getUniversityId(), role);
        return userMapper.toResponseDTO(savedUser);
    }

    /**
     * Replaces the editable profile fields of the target account.
     *
     * <p>The owner may replace their own profile. Administrators may manage student
     * and faculty profiles; librarians may also manage administrator profiles.
     * Neither role may manage another librarian profile.
     * This method changes only first name, last name, middle initial, and email.
     * The managed entity is persisted by Hibernate dirty checking at commit.</p>
     *
     * @param callerId university ID of the authenticated caller
     * @param targetId university ID identifying the account to update
     * @param request complete replacement profile fields
     * @param authorities roles granted to the authenticated caller
     * @return the updated public profile without password data
     * @throws AccessDeniedException if the caller cannot manage the target account
     * @throws InvalidRequestException if the request or profile values are invalid
     * @throws UserNotFoundException if the target account does not exist
     */
    @Transactional
    public UserResponseDTO replaceUserProfile(
            String callerId,
            String targetId,
            UserReplaceRequestDTO request,
            Collection<? extends GrantedAuthority> authorities
    ) {
        // Reject a missing body before reading any of its fields.
        if (request == null) {
            throw new InvalidRequestException("User profile cannot be null");
        }

        // Normalize both IDs so the owner comparison uses the same format as storage.
        String normalizedCallerId = normalizeAndValidateUniversityId(callerId);
        String normalizedTargetId = normalizeAndValidateUniversityId(targetId);

        // Deny a patron looking at someone else before the lookup, so 404 versus 403 cannot reveal registered IDs.
        accessPolicy.requireOwnerOrStaff(normalizedCallerId, normalizedTargetId, authorities);

        // Load the target account whose profile is being replaced.
        User user = userRepository.findByUniversityId(normalizedTargetId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));

        // Check ownership or staff permission before exposing or changing profile data.
        accessPolicy.requireAccountAccess(normalizedCallerId, normalizedTargetId, user.getUserRole(), authorities);
        rejectDemoOwnerChange(normalizedCallerId, normalizedTargetId);

        // Require every field for this full replacement and enforce DTO constraints.
        validateRequest(request);

        // Trim names and normalize the email before storing them.
        String firstName = request.getFirstName().trim();
        String lastName = request.getLastName().trim();
        String middleInitial = request.getMiddleInitial() == null
                ? null
                : request.getMiddleInitial().trim();
        String email = normalizeAndValidateEmail(request.getEmail());

        // Treat a blank middle initial as absent in the profile.
        if (middleInitial != null && middleInitial.isBlank()) {
            middleInitial = null;
        }

        // An unchanged email is valid; a different email must be unique.
        if (!email.equals(user.getEmail())
                && userRepository.existsByEmailIgnoreCase(email)) {
            throw new InvalidRequestException("Email is already registered");
        }

        // Replace only profile fields; university ID and account fields stay fixed.
        user.setFirstName(firstName);
        user.setLastName(lastName);
        user.setMiddleInitial(middleInitial);
        user.setEmail(email);
        audit.record(AuditAction.PROFILE_CHANGED, AuditEntityType.USER, user.getUniversityId(), user.getUserRole());
        // Return the public DTO and let transaction commit persist dirty changes.
        return userMapper.toResponseDTO(user);
    }

    /**
     * Applies a validated partial profile update to the target account.
     *
     * <p>The owner may update their own profile. Administrators may manage student
     * and faculty profiles; librarians may also manage administrator profiles.
     * {@code null} fields remain unchanged;
     * supplied values are normalized and validated before assignment.</p>
     *
     * @param callerId university ID of the authenticated caller
     * @param targetId university ID identifying the account to update
     * @param request fields supplied for the partial update
     * @param authorities roles granted to the authenticated caller
     * @return the updated public profile without password data
     * @throws AccessDeniedException if the caller cannot manage the target account
     * @throws InvalidRequestException if the request or a supplied value is invalid
     * @throws UserNotFoundException if the target account does not exist
     */
    @Transactional
    public UserResponseDTO updateUser(
            String callerId,
            String targetId,
            UserPatchRequestDTO request,
            Collection<? extends GrantedAuthority> authorities
    ) {
        // Reject a missing request before reading any supplied fields.
        if (request == null) {
            throw new InvalidRequestException("User update request cannot be null");
        }

        // Normalize both IDs so authorization compares canonical university IDs.
        String normalizedCallerId = normalizeAndValidateUniversityId(callerId);
        String normalizedTargetId = normalizeAndValidateUniversityId(targetId);

        // Deny a patron looking at someone else before the lookup, so 404 versus 403 cannot reveal registered IDs.
        accessPolicy.requireOwnerOrStaff(normalizedCallerId, normalizedTargetId, authorities);

        // Load the account named by the target ID in the route.
        User user = userRepository.findByUniversityId(normalizedTargetId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));

        // Prevent a caller from changing another account without owner or staff permission.
        accessPolicy.requireAccountAccess(normalizedCallerId, normalizedTargetId, user.getUserRole(), authorities);
        rejectDemoOwnerChange(normalizedCallerId, normalizedTargetId);

        // Normalize supplied values without changing the request object.
        UserPatchRequestDTO normalizedRequest = new UserPatchRequestDTO(
                trimNullable(request.getFirstName()),
                trimNullable(request.getLastName()),
                normalizeMiddleInitial(request.getMiddleInitial()),
                normalizeNullableEmail(request.getEmail())
        );

        // Apply DTO constraints for size, email format, and middle-initial format.
        validateRequest(normalizedRequest);

        // Reject blank names because @Size alone permits blank strings.
        validateIfPresent(normalizedRequest.getFirstName(), "First name");
        validateIfPresent(normalizedRequest.getLastName(), "Last name");

        // Reject blank email input because @Email permits an empty value.
        validateIfPresent(normalizedRequest.getEmail(), "Email");

        // Reuse the normalized email for conflict checking and assignment.
        String newEmail = normalizedRequest.getEmail();

        // Check uniqueness only when the email is actually changing.
        if (newEmail != null
                && !newEmail.equals(user.getEmail())
                && userRepository.existsByEmailIgnoreCase(newEmail)) {
            throw new InvalidRequestException("Email is already registered");
        }

        // Apply only supplied fields.
        if (normalizedRequest.getFirstName() != null) {
            user.setFirstName(normalizedRequest.getFirstName());
        }

        // Preserve the current last name when it was omitted.
        if (normalizedRequest.getLastName() != null) {
            user.setLastName(normalizedRequest.getLastName());
        }

        // Preserve the current middle initial when it was omitted or blank.
        if (normalizedRequest.getMiddleInitial() != null) {
            user.setMiddleInitial(normalizedRequest.getMiddleInitial());
        }

        // Preserve the current email when it was omitted.
        if (newEmail != null) {
            user.setEmail(newEmail);
        }
        audit.record(AuditAction.PROFILE_CHANGED, AuditEntityType.USER, user.getUniversityId(), user.getUserRole());

        // Return a response DTO; dirty checking persists the managed entity.
        return userMapper.toResponseDTO(user);
    }

    /**
     * Changes the password for the target account.
     *
     * <p>Owners must provide their current password. Staff-assisted recovery uses
     * the separate reset method so it cannot bypass the required-change flag.
     * Passwords are validated and only the encoded new hash
     * is stored; transaction commit persists the managed entity.</p>
     *
     * @param callerId university ID of the authenticated caller
     * @param targetId university ID identifying the account whose password changes
     * @param request current password for an owner change and the new password
     * @param authorities roles granted to the authenticated caller
     * @throws AccessDeniedException if the caller cannot manage the target account
     * @throws InvalidRequestException if the request is missing or the current password is incorrect
     * @throws UserNotFoundException if the target account does not exist
     * @throws ConstraintViolationException if the new password violates policy
     */
    @Transactional
    public void updatePassword(
            String callerId,
            String targetId,
            PasswordChangeRequestDTO request,
            Collection<? extends GrantedAuthority> authorities
    ) {
        // Reject a missing body before reading either password.
        if (request == null) {
            throw new InvalidRequestException("Password update request cannot be null");
        }

        // Reject malformed passwords before querying the account. This also protects
        // direct service callers that bypass controller DTO validation.
        validateRequest(request);

        // Do not let BCrypt silently truncate a multibyte replacement password.
        if (!PasswordPolicy.isWithinBcryptByteLimit(request.getNewPassword())) {
            throw new InvalidRequestException("Password must not exceed 72 UTF-8 bytes");
        }

        // Normalize caller and target IDs before checking ownership.
        String normalizedCallerId = normalizeAndValidateUniversityId(callerId);
        String normalizedTargetId = normalizeAndValidateUniversityId(targetId);

        // Only the owner can clear the recovery flag by proving knowledge of the current password. Checking before the
        // lookup also keeps the route from revealing whether another ID exists.
        if (!normalizedCallerId.equals(normalizedTargetId)) {
            throw new AccessDeniedException("Access denied");
        }

        // Load the account whose password hash may be replaced.
        User user = userRepository.findByUniversityId(normalizedTargetId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));
        accessPolicy.requireAccountAccess(normalizedCallerId, normalizedTargetId, user.getUserRole(), authorities);
        validateRequiredValue(request.getCurrentPassword(), "Current password");
        if (!passwordEncoder.matches(request.getCurrentPassword(), user.getPasswordHash())) {
            throw new InvalidRequestException("Current password is incorrect", "PASSWORD_CURRENT_INCORRECT");
        }

        // A public demo account may only complete a required change; otherwise a visitor could lock others out.
        if (demoAccounts.isLocked(user.getUniversityId()) && !user.isMustChangePassword()) {
            throw new DemoAccountLockedException();
        }
        rejectWeakPassword(request.getNewPassword(), user.getUniversityId(), user.getEmail());

        // Encode the new password before assigning it to the entity.
        String encodedPasswordHash =
                passwordEncoder.encode(request.getNewPassword());

        // Replace only the stored hash; raw password values never reach the entity.
        user.setPasswordHash(encodedPasswordHash);
        user.setMustChangePassword(false);
        // Revoke every token issued before this change, including the one that made this request.
        user.setPasswordVersion(user.getPasswordVersion() + 1);
        audit.record(AuditAction.PASSWORD_CHANGED, AuditEntityType.USER, user.getUniversityId(), user.getUserRole());
    }

    /** Resets a managed account with a temporary password and records the required follow-up change. */
    @Transactional
    public void resetPassword(String callerId, String targetId, PasswordResetRequestDTO request,
                              Collection<? extends GrantedAuthority> authorities) {
        // A missing body is invalid regardless of the target account.
        if (request == null) {
            throw new InvalidRequestException("Password reset request cannot be null");
        }
        String normalizedCallerId = normalizeAndValidateUniversityId(callerId);
        String normalizedTargetId = normalizeAndValidateUniversityId(targetId);
        User user = userRepository.findByUniversityId(normalizedTargetId)
                .orElseThrow(() -> new UserNotFoundException("User not found"));
        // Check identity and target role before processing the supplied password.
        accessPolicy.requirePasswordReset(normalizedCallerId, normalizedTargetId, user.getUserRole(), authorities);
        validateRequest(request);
        if (!PasswordPolicy.isWithinBcryptByteLimit(request.temporaryPassword())) {
            throw new InvalidRequestException("Password must not exceed 72 UTF-8 bytes");
        }
        // A guessable temporary password would let anyone who knows the reset happened sign in first.
        rejectWeakPassword(request.temporaryPassword(), user.getUniversityId(), user.getEmail());
        user.setPasswordHash(passwordEncoder.encode(request.temporaryPassword()));
        user.setMustChangePassword(true);
        // End any session the owner (or someone holding their old password) still has open.
        user.setPasswordVersion(user.getPasswordVersion() + 1);
        audit.record(AuditAction.PASSWORD_RESET, AuditEntityType.USER, user.getUniversityId(), user.getUserRole());
        // Count successful resets without account identifiers or password data in metric labels.
        meterRegistry.counter("libro.auth.password_resets").increment();
    }

    /**
     * Validates any request DTO with Jakarta Bean Validation.
     *
     * @param request the DTO to validate
     * @param <T> the DTO type
     * @throws ConstraintViolationException when one or more constraints fail
     */
    /**
     * Refuses a password that meets the composition rule but is common or built from the account's own details.
     *
     * @param password the candidate password
     * @param universityId the account's university ID
     * @param email the account's email
     * @throws InvalidRequestException with code {@code PASSWORD_TOO_WEAK} when the password is too guessable
     */
    private void rejectWeakPassword(String password, String universityId, String email) {
        PasswordPolicy.weakness(password, universityId, email).ifPresent(reason -> {
            throw new InvalidRequestException(reason, "PASSWORD_TOO_WEAK");
        });
    }

    /**
     * Refuses an owner's own change to a public demo account. Staff changes to the account stay allowed.
     *
     * @param callerId normalized caller ID
     * @param targetId normalized target ID
     * @throws DemoAccountLockedException when the owner targets a locked demo account
     */
    private void rejectDemoOwnerChange(String callerId, String targetId) {
        if (callerId.equals(targetId) && demoAccounts.isLocked(targetId)) {
            throw new DemoAccountLockedException();
        }
    }

    private <T> void validateRequest(T request) {
        // Collect every violation so callers receive the complete result.
        Set<ConstraintViolation<T>> violations = validator.validate(request);

        if (!violations.isEmpty()) {
            throw new ConstraintViolationException(violations);
        }
    }

    /**
     * Trims an optional update value while preserving {@code null} as omission.
     *
     * @param value the optional value
     * @return the trimmed value, or {@code null}
     */
    private String trimNullable(String value) {
        // Preserve null as omission instead of converting it to an empty string.
        return value == null ? null : value.trim();
    }

    /**
     * Normalizes an optional email using the same lowercase rule as creation.
     *
     * @param email the optional email
     * @return the normalized email, or {@code null}
     */
    private String normalizeNullableEmail(String email) {
        // Preserve null so an omitted email does not overwrite the current value.
        return normalizeEmail(email);
    }

    /**
     * Trims and lowercases an email using a locale-independent rule.
     *
     * @param email the email value, or {@code null}
     * @return the normalized email, or {@code null}
     */
    private String normalizeEmail(String email) {
        // Use a stable locale for lowercase conversion and preserve null input.
        return email == null ? null : email.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Trims an optional middle initial and treats blank input as omitted.
     *
     * @param middleInitial the optional middle initial
     * @return the trimmed middle initial, or {@code null}
     */
    private String normalizeMiddleInitial(String middleInitial) {
        // Preserve null as omission.
        if (middleInitial == null) {
            return null;
        }

        // Trim whitespace before applying the one-letter constraint.
        String normalized = middleInitial.trim();

        // Treat empty or whitespace-only input as omitted.
        return normalized.isEmpty() ? null : normalized;
    }

    /**
     * Rejects blank values when a partial-update field was explicitly supplied.
     *
     * @param value the optional field value
     * @param fieldName the human-readable field name
     */
    private void validateIfPresent(String value, String fieldName) {
        // Treat null as omission; reject only supplied blank values.
        if (value != null && value.isBlank()) {
            throw new InvalidRequestException(fieldName + " cannot be blank");
        }
    }

    /**
     * Returns the role-filtered account directory for an administrator or librarian.
     *
     * <p>Both filters are optional: a {@code null} role and a blank or {@code null} {@code q} list every
     * account the caller may see. A requested role outside the caller's scope is rejected.</p>
     *
     * @param pageable page number, page size, and optional sorting rules
     * @param callerId university ID of the authenticated caller
     * @param authorities roles granted to the authenticated caller
     * @param role optional role filter
     * @param q optional case-insensitive literal substring of university ID, name, or email
     * @return the caller's permitted page of public account profiles
     * @throws AccessDeniedException if the caller is not staff or the role is outside the caller's scope
     * @throws InvalidRequestException if pageable is null or contains an unsupported sort field
     */
    @Transactional(readOnly = true)
    public Page<UserResponseDTO> getAllUsers(Pageable pageable, String callerId,
            Collection<? extends GrantedAuthority> authorities, UserRole role, String q) {
        // Enforce the directory boundary even if a service caller bypasses SecurityConfig.
        normalizeAndValidateUniversityId(callerId);
        accessPolicy.requireStaff(authorities);

        // Guard service callers that bypass Spring MVC pagination binding.
        if (pageable == null) {
            throw new InvalidRequestException("Pageable cannot be null");
        }

        // Restrict sort properties so client input cannot select arbitrary entity fields.
        if (pageable.getSort().stream().anyMatch(order -> !SORTABLE_USER_FIELDS.contains(order.getProperty()))) {
            throw new InvalidRequestException("Unsupported user sort field. Allowed fields: universityId, firstName, lastName, middleInitial, email, userRole, userCourse, major");
        }

        // Library assistants see students/faculty; the librarian also sees assistants.
        var visibleRoles = accessPolicy.visibleRoles(authorities);
        if (role != null && !visibleRoles.contains(role)) {
            throw new AccessDeniedException("Access denied");
        }
        return (role == null && (q == null || q.isBlank())
                ? userRepository.findByUserRoleIn(visibleRoles, pageable)
                : userRepository.searchDirectory(visibleRoles, role, q == null ? "" : q.trim(), pageable))
                .map(userMapper::toResponseDTO);
    }

    /**
     * Finds a user profile after checking owner or staff access.
     *
     * @param callerId university ID of the authenticated caller
     * @param targetId university ID identifying the requested account
     * @param authorities roles granted to the authenticated caller
     * @return the matching user without password data
     * @throws AccessDeniedException if the caller cannot view the target account
     * @throws UserNotFoundException if no matching user exists
     * @throws InvalidRequestException if the university ID format is invalid
     */
    @Transactional(readOnly = true)
    public UserResponseDTO getUserByUniversityId(
            String callerId,
            String targetId,
            Collection<? extends GrantedAuthority> authorities
    ) {
        // Normalize the caller and target identifiers before comparing or querying.
        String normalizedCallerId = normalizeAndValidateUniversityId(callerId);
        String normalizedTargetId = normalizeAndValidateUniversityId(targetId);

        // Deny a patron looking at someone else before the lookup, so 404 versus 403 cannot reveal registered IDs.
        accessPolicy.requireOwnerOrStaff(normalizedCallerId, normalizedTargetId, authorities);

        // Load the requested profile using the target ID from the route.
        User user = userRepository.findByUniversityId(normalizedTargetId)
                .orElseThrow(() -> new UserNotFoundException(normalizedTargetId));

        // Check the caller's role and the target account's role before returning the profile.
        accessPolicy.requireAccountAccess(normalizedCallerId, normalizedTargetId, user.getUserRole(), authorities);

        // Keep the persistence entity inside the service boundary.
        return userMapper.toResponseDTO(user);
    }

    /**
     * Deletes the caller's student/faculty account or another account permitted by role.
     *
     * @param callerId university ID of the authenticated caller
     * @param targetId university ID identifying the account to delete
     * @param authorities roles granted to the authenticated caller
     * @throws UserNotFoundException if no matching user exists
     * @throws AccessDeniedException if neither ownership nor a staff rule permits deletion
     * @throws InvalidRequestException if the university ID format is invalid
     * @throws org.springframework.dao.DataIntegrityViolationException if loan history references the account
     */
    @Transactional
    public void deleteUserByUniversityId(
            String callerId,
            String targetId,
            Collection<? extends GrantedAuthority> authorities
    ) {
        // Normalize both IDs before querying or deciding whether the caller owns the target.
        String normalizedCallerId = normalizeAndValidateUniversityId(callerId);
        String normalizedTargetId = normalizeAndValidateUniversityId(targetId);
        log.debug("Attempting to delete user with university ID: {}", normalizedTargetId);

        // Deny a patron looking at someone else before the lookup, so 404 versus 403 cannot reveal registered IDs.
        accessPolicy.requireOwnerOrStaff(normalizedCallerId, normalizedTargetId, authorities);

        // Load the account so its role can be checked before deletion.
        User user = userRepository.findByUniversityId(normalizedTargetId)
                .orElseThrow(() -> new UserNotFoundException(normalizedTargetId));

        // Students/faculty may delete themselves; staff may delete the roles they manage.
        accessPolicy.requireCanDelete(normalizedCallerId, normalizedTargetId, user.getUserRole(), authorities);
        rejectDemoOwnerChange(normalizedCallerId, normalizedTargetId);

        // Delete the managed entity within this transaction.
        if (userRepository.hasLoanHistory(user.getId())) {
            throw new app.global.exception.ConflictException(
                    "Account has loan history and must be retained", "RESOURCE_HAS_HISTORY");
        }
        userRepository.delete(user);
        try {
            // Flush within this method so a concurrent loan-history FK conflict receives the same code.
            userRepository.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            throw new app.global.exception.ConflictException(
                    "Account has loan history and must be retained", "RESOURCE_HAS_HISTORY");
        }
        audit.record(AuditAction.ACCOUNT_DELETED, AuditEntityType.USER, normalizedTargetId, user.getUserRole());
    }

    /**
     * Trims and validates a university ID using the API's required format.
     *
     * @param universityId the supplied university ID
     * @return the trimmed university ID
     * @throws InvalidRequestException if the ID is blank or malformed
     */
    private String normalizeAndValidateUniversityId(String universityId) {
        // Trim before checking the ID format used by persistence and ownership checks.
        String normalizedUniversityId = universityId == null
                ? null
                : universityId.trim();

        if (normalizedUniversityId == null || normalizedUniversityId.isBlank()) {
            throw new InvalidRequestException("University ID cannot be null or blank");
        }

        // Enforce the expected four-digit, dash, four-digit format.
        if (!normalizedUniversityId.matches("\\d{4}-\\d{4}")) {
            throw new InvalidRequestException(
                    "University ID must follow this format: 2025-4321"
            );
        }

        return normalizedUniversityId;
    }

    /**
     * Enforces the relationship between role, course, and IT major.
     *
     * @param request the user creation request containing academic fields
     * @throws InvalidRequestException if the role, course, and major combination is invalid
     */
    private void validateAcademicRules(UserCreateRequestDTO request, UserRole role) {
        UserCourse course = request.getUserCourse();

        if (role != UserRole.STUDENT) {
            // Faculty and library staff do not have student course or major values.
            if (course != null || request.getMajor() != null) {
                throw new InvalidRequestException(
                        "Non-student accounts cannot have a course or a major"
                );
            }
            return;
        }

        if (course == null) {
            // Students must belong to a course.
            throw new InvalidRequestException("Students must have a course");
        }

        // A major applies only to IT students, and IT students must choose one.
        if ((course == UserCourse.EMC || course == UserCourse.IS)
                && request.getMajor() != null) {
            throw new InvalidRequestException("Only IT students can have majors");
        }

        if (course == UserCourse.IT && request.getMajor() == null) {
            throw new InvalidRequestException("IT students must have a major");
        }
    }


    /**
     * Trims, lowercases, and validates an email using a locale-independent
     * normalization rule.
     *
     * @param email the supplied email address
     * @return the normalized email address
     * @throws InvalidRequestException if the email is blank
     */
    private String normalizeAndValidateEmail(String email) {
        // Normalize before checking required-value rules.
        String normalizedEmail = normalizeEmail(email);

        // validates if null or blank
        validateRequiredValue(normalizedEmail, "Email");

        return normalizedEmail;
    }

    /**
     * Ensures values required by the persistence model are not blank when the
     * service is called directly without controller validation.
     *
     * @param value the value to check
     * @param fieldName the field's human-readable name for the error message
     * @throws InvalidRequestException if the value is null or blank
     */
    private void validateRequiredValue(String value, String fieldName) {
        // Keep required-field checks active for internal service callers too.
        if (value == null || value.isBlank()) {
            throw new InvalidRequestException(fieldName + " cannot be null or blank");
        }
    }
}
