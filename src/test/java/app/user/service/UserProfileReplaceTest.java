package app.user.service;

import app.audit.entity.AuditAction;
import app.audit.entity.AuditEntityType;
import app.audit.service.AuditService;
import app.global.exception.InvalidRequestException;
import app.user.dto.UserReplaceRequestDTO;
import app.user.dto.UserResponseDTO;
import app.user.entity.User;
import app.user.entity.enums.UserRole;
import app.user.exception.UserNotFoundException;
import app.user.mapper.UserMapper;
import app.user.repository.UserRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Unit tests for full profile replacement. */
class UserProfileReplaceTest {

    private static final String ID = "2025-4321";
    private static final List<GrantedAuthority> STUDENT = List.of(new SimpleGrantedAuthority("ROLE_STUDENT"));

    private final UserRepository repository = mock(UserRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final ValidatorFactory validatorFactory = Validation.buildDefaultValidatorFactory();
    private final UserService service = new UserService(repository, mock(PasswordEncoder.class), new UserMapper(),
            validatorFactory.getValidator(), new UserAccessPolicy(), new SimpleMeterRegistry(), audit,
            new DemoAccountPolicy(List.of()));
    private final User user = new User();

    @BeforeEach
    void setUp() {
        user.setUniversityId(ID);
        user.setFirstName("Old");
        user.setLastName("Name");
        user.setEmail("old@example.com");
        user.setUserRole(UserRole.STUDENT);
        when(repository.findByUniversityId(ID)).thenReturn(Optional.of(user));
    }

    @AfterEach
    void tearDown() {
        validatorFactory.close();
    }

    private UserResponseDTO replace(UserReplaceRequestDTO request) {
        return service.replaceUserProfile(ID, ID, request, STUDENT);
    }

    @Test
    void replacesAndNormalizesEveryProfileField() {
        replace(new UserReplaceRequestDTO(" New ", " Person ", "B", "NEW@Example.COM"));

        assertEquals("New", user.getFirstName());
        assertEquals("Person", user.getLastName());
        assertEquals("B", user.getMiddleInitial());
        assertEquals("new@example.com", user.getEmail());
        verify(audit).record(AuditAction.PROFILE_CHANGED, AuditEntityType.USER, ID, UserRole.STUDENT);
    }

    @Test
    void missingOrBlankMiddleInitialIsStoredAsAbsent() {
        user.setMiddleInitial("A");
        replace(new UserReplaceRequestDTO("New", "Person", null, "old@example.com"));
        assertNull(user.getMiddleInitial());

        replace(new UserReplaceRequestDTO("New", "Person", " ", "old@example.com"));
        assertNull(user.getMiddleInitial());
        verify(repository, never()).existsByEmailIgnoreCase(anyString());
    }

    @Test
    void rejectsAnEmailAnotherAccountUses() {
        when(repository.existsByEmailIgnoreCase("taken@example.com")).thenReturn(true);

        assertThrows(InvalidRequestException.class,
                () -> replace(new UserReplaceRequestDTO("New", "Person", null, "taken@example.com")));
        assertEquals("old@example.com", user.getEmail());
    }

    @Test
    void rejectsMissingAndInvalidRequests() {
        assertThrows(InvalidRequestException.class, () -> replace(null));
        assertThrows(ConstraintViolationException.class,
                () -> replace(new UserReplaceRequestDTO("", "", null, "bad")));
    }

    @Test
    void reportsAMissingAccount() {
        when(repository.findByUniversityId(ID)).thenReturn(Optional.empty());

        assertThrows(UserNotFoundException.class,
                () -> replace(new UserReplaceRequestDTO("New", "Person", null, "old@example.com")));
    }
}
