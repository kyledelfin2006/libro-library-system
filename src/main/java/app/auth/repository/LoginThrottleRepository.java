package app.auth.repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Stores per-account sign-in failures in {@code login_throttle}. The table has no JPA entity: each operation is one
 * atomic SQL statement, so concurrent failures for the same ID cannot lose an increment.
 */
@Repository
public class LoginThrottleRepository {

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * Creates the repository.
     *
     * @param jdbc the application's JDBC access
     */
    public LoginThrottleRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Returns when the ID's current block ends, if it is blocked at {@code now}.
     *
     * @param universityId the submitted university ID
     * @param now the current instant
     * @return the end of the active block, or empty when the ID may try to sign in
     */
    public Optional<Instant> activeBlockEnd(String universityId, Instant now) {
        return jdbc.query("""
                        SELECT blocked_until FROM login_throttle
                        WHERE university_id = :id AND blocked_until > :now
                        """,
                new MapSqlParameterSource("id", universityId).addValue("now", utc(now)),
                (rs, row) -> rs.getObject(1, OffsetDateTime.class).toInstant()).stream().findFirst();
    }

    /**
     * Counts one failure atomically and starts a block when the count reaches the limit.
     * <p>
     * A failure inside the current window increments the count; a failure after the window has passed starts a new
     * window at one. When the resulting count reaches {@code maxFailures}, the block ends at {@code blockUntil}.
     * </p>
     *
     * @param universityId the submitted university ID
     * @param now the current instant
     * @param windowStart failures older than this belong to an expired window
     * @param maxFailures the count that starts a block
     * @param blockUntil the end of a block started by this failure
     * @return true when this failure started a block
     */
    public boolean recordFailure(String universityId, Instant now, Instant windowStart, int maxFailures,
                                 Instant blockUntil) {
        Boolean blocked = jdbc.queryForObject("""
                        INSERT INTO login_throttle AS t (university_id, failures, first_failure_at, blocked_until)
                        VALUES (:id, 1, :now, CASE WHEN 1 >= :max THEN :blockUntil END)
                        ON CONFLICT (university_id) DO UPDATE SET
                            failures = CASE WHEN t.first_failure_at > :windowStart THEN t.failures + 1 ELSE 1 END,
                            first_failure_at = CASE WHEN t.first_failure_at > :windowStart
                                                    THEN t.first_failure_at ELSE :now END,
                            blocked_until = CASE
                                WHEN (CASE WHEN t.first_failure_at > :windowStart THEN t.failures + 1 ELSE 1 END) >= :max
                                THEN :blockUntil ELSE t.blocked_until END
                        RETURNING blocked_until = :blockUntil
                        """,
                new MapSqlParameterSource("id", universityId)
                        .addValue("now", utc(now))
                        .addValue("windowStart", utc(windowStart))
                        .addValue("max", maxFailures)
                        .addValue("blockUntil", utc(blockUntil)),
                Boolean.class);
        return Boolean.TRUE.equals(blocked);
    }

    /**
     * Forgets the failures for an ID after a successful sign-in.
     *
     * @param universityId the authenticated university ID
     */
    public void clear(String universityId) {
        jdbc.update("DELETE FROM login_throttle WHERE university_id = :id", new MapSqlParameterSource("id", universityId));
    }

    /**
     * Deletes rows whose counting window and block have both passed.
     *
     * @param windowStart rows whose window began before this are expired
     * @param now the current instant
     * @return the number of rows removed
     */
    public int purgeExpired(Instant windowStart, Instant now) {
        return jdbc.update("""
                        DELETE FROM login_throttle
                        WHERE first_failure_at <= :windowStart AND (blocked_until IS NULL OR blocked_until <= :now)
                        """,
                new MapSqlParameterSource("windowStart", utc(windowStart)).addValue("now", utc(now)));
    }

    /** Binds an instant as a UTC offset date-time, which PostgreSQL stores exactly in a timestamptz column. */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
