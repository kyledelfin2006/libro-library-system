package app.auth.service;

import app.audit.entity.AuditAction;
import app.audit.entity.AuditEntityType;
import app.audit.service.AuditService;
import app.auth.config.LoginThrottleProperties;
import app.auth.exception.LoginThrottledException;
import app.auth.repository.LoginThrottleRepository;
import app.user.entity.User;
import app.user.entity.enums.UserRole;
import app.user.repository.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Pins how the per-account throttle refuses, counts, and audits sign-in attempts. */
class LoginThrottleServiceTest {

    private static final String ID = "2025-4321";
    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    private final LoginThrottleRepository repository = mock(LoginThrottleRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final LoginThrottleService service = new LoginThrottleService(repository,
            new LoginThrottleProperties(5, 900, 600), users, audit, Clock.fixed(NOW, ZoneOffset.UTC));

    /** A blocked ID is refused with the seconds left, rounded up. */
    @Test
    void blockedIdIsRefusedWithSecondsLeft() {
        when(repository.activeBlockEnd(ID, NOW)).thenReturn(Optional.of(NOW.plusMillis(30_200)));
        assertThatThrownBy(() -> service.requireNotBlocked(ID))
                .isInstanceOfSatisfying(LoginThrottledException.class,
                        e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(31));
    }

    /** An ID without an active block may try. */
    @Test
    void unblockedIdMayTry() {
        when(repository.activeBlockEnd(ID, NOW)).thenReturn(Optional.empty());
        assertThatCode(() -> service.requireNotBlocked(ID)).doesNotThrowAnyException();
    }

    /** A failure uses the configured window and block, and is audited with the account's role. */
    @Test
    void failureIsCountedAndAudited() {
        User user = new User();
        user.setUserRole(UserRole.FACULTY);
        when(users.findByUniversityId(ID)).thenReturn(Optional.of(user));

        service.recordFailure(ID);

        verify(repository).recordFailure(ID, NOW, NOW.minusSeconds(900), 5, NOW.plusSeconds(600));
        verify(audit).record(AuditAction.LOGIN_FAILED, AuditEntityType.USER, ID, UserRole.FACULTY);
        verify(audit, never()).record(eq(AuditAction.LOGIN_BLOCKED), any(), any(), any());
    }

    /** The failure that starts a block is also audited as a block; unknown IDs carry no role. */
    @Test
    void blockStartIsAudited() {
        when(users.findByUniversityId(ID)).thenReturn(Optional.empty());
        when(repository.recordFailure(eq(ID), any(), any(), anyInt(), any())).thenReturn(true);

        service.recordFailure(ID);

        verify(audit).record(AuditAction.LOGIN_FAILED, AuditEntityType.USER, ID, null);
        verify(audit).record(AuditAction.LOGIN_BLOCKED, AuditEntityType.USER, ID, null);
    }
}
