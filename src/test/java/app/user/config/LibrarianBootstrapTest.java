package app.user.config;

import app.user.entity.User;
import app.user.entity.enums.UserRole;
import app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Unit tests for first-librarian configuration rules and startup provisioning. */
class LibrarianBootstrapTest {

    private static final String HASH = "$2a$10$" + "a".repeat(53);

    private final UserRepository repository = mock(UserRepository.class);

    private static LibrarianBootstrapProperties complete() {
        return new LibrarianBootstrapProperties(" 2025-0001 ", " Head@Example.COM ", " Ada ", " Cruz ", HASH);
    }

    @Test
    void completeValuesAreNormalizedAndRedacted() {
        LibrarianBootstrapProperties properties = complete();

        assertTrue(properties.configured());
        assertEquals("2025-0001", properties.universityId());
        assertEquals("head@example.com", properties.email());
        assertEquals("LibrarianBootstrapProperties[configured=true]", properties.toString());
    }

    @Test
    void blankValuesDisableProvisioning() {
        LibrarianBootstrapProperties properties = new LibrarianBootstrapProperties(null, " ", "", null, null);

        assertFalse(properties.configured());
        new LibrarianBootstrapRunner(properties, repository).run(null);
        verifyNoInteractions(repository);
    }

    /** Each row breaks one rule of an otherwise complete configuration. */
    @ParameterizedTest
    @CsvSource({
            "'', a@b.co, Ada, Cruz, valid",
            "2025-0001, '', Ada, Cruz, valid",
            "2025-0001, a@b.co, '', Cruz, valid",
            "2025-0001, a@b.co, Ada, '', valid",
            "2025-0001, a@b.co, Ada, Cruz, ''",
            "2025-0001, a@b.co, Ada, Cruz, plaintext",
            "20250001, a@b.co, Ada, Cruz, valid",
            "2025-0001, not-an-email, Ada, Cruz, valid",
            "2025-0001, a@b.co, AdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAda, Cruz, valid",
            "2025-0001, a@b.co, Ada, AdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAdaAda, valid"
    })
    void invalidConfigurationFailsStartup(String id, String email, String first, String last, String hash) {
        String passwordHash = "valid".equals(hash) ? HASH : hash;

        assertThrows(IllegalArgumentException.class,
                () -> new LibrarianBootstrapProperties(id, email, first, last, passwordHash));
    }

    @Test
    void overlongEmailFailsStartup() {
        String email = "a".repeat(150) + "@example.com";

        assertThrows(IllegalArgumentException.class,
                () -> new LibrarianBootstrapProperties("2025-0001", email, "Ada", "Cruz", HASH));
    }

    @Test
    void createsTheFirstLibrarian() {
        new LibrarianBootstrapRunner(complete(), repository).run(null);

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(repository).save(saved.capture());
        assertEquals("2025-0001", saved.getValue().getUniversityId());
        assertEquals("head@example.com", saved.getValue().getEmail());
        assertEquals("Ada", saved.getValue().getFirstName());
        assertEquals("Cruz", saved.getValue().getLastName());
        assertEquals(HASH, saved.getValue().getPasswordHash());
        assertEquals(UserRole.LIBRARIAN, saved.getValue().getUserRole());
        assertNull(saved.getValue().getUserCourse());
    }

    @Test
    void doesNothingWhenALibrarianExists() {
        when(repository.existsByUserRole(UserRole.LIBRARIAN)).thenReturn(true);

        new LibrarianBootstrapRunner(complete(), repository).run(null);

        verify(repository, never()).save(any());
    }
}
