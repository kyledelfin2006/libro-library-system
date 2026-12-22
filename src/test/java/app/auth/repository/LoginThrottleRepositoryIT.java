package app.auth.repository;

import app.LibraryApplication;
import app.support.PostgresTestConfig;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the throttle's atomic upsert, block, reset, and purge SQL against real PostgreSQL (V10). */
@ActiveProfiles("test")
@SpringBootTest(classes = LibraryApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestConfig.class)
@ResourceLock("postgres")
class LoginThrottleRepositoryIT {

    private static final String ID = "2025-7777";
    private static final Instant T0 = Instant.parse("2026-12-20T10:00:00Z");
    private static final long WINDOW = 900;
    private static final long BLOCK = 600;

    @Autowired LoginThrottleRepository repository;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void empty() {
        jdbc.update("DELETE FROM login_throttle");
    }

    private boolean fail(Instant at) {
        return repository.recordFailure(ID, at, at.minusSeconds(WINDOW), 3, at.plusSeconds(BLOCK));
    }

    /** The third failure in one window starts a block that ends after the block length. */
    @Test
    void blocksAtTheLimitWithinOneWindow() {
        assertThat(fail(T0)).isFalse();
        assertThat(fail(T0.plusSeconds(10))).isFalse();
        assertThat(repository.activeBlockEnd(ID, T0.plusSeconds(11))).isEmpty();
        assertThat(fail(T0.plusSeconds(20))).isTrue();
        assertThat(repository.activeBlockEnd(ID, T0.plusSeconds(21))).contains(T0.plusSeconds(20 + BLOCK));
        assertThat(repository.activeBlockEnd(ID, T0.plusSeconds(20 + BLOCK))).isEmpty();
    }

    /** A failure after the window has passed starts counting again from one. */
    @Test
    void expiredWindowRestartsTheCount() {
        fail(T0);
        fail(T0.plusSeconds(10));
        assertThat(fail(T0.plusSeconds(WINDOW + 1))).isFalse();
        assertThat(jdbc.queryForObject("SELECT failures FROM login_throttle WHERE university_id = ?", Integer.class, ID))
                .isEqualTo(1);
    }

    /** A successful sign-in clears the row; the purge removes only rows whose window and block have passed. */
    @Test
    void clearAndPurgeRemoveRows() {
        fail(T0);
        repository.clear(ID);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM login_throttle", Integer.class)).isZero();

        fail(T0);
        Instant later = T0.plusSeconds(60);
        assertThat(repository.purgeExpired(later.minusSeconds(WINDOW), later)).isZero();
        Instant afterWindow = T0.plusSeconds(WINDOW + 1);
        assertThat(repository.purgeExpired(afterWindow.minusSeconds(WINDOW), afterWindow)).isEqualTo(1);
    }
}
