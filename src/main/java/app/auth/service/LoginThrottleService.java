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
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Limits password guessing against one account from any number of IP addresses, and records failed and blocked
 * sign-ins in the audit trail.
 * <p>
 * The per-IP limiter stops one client from hammering the login route; this service stops a distributed attack on a
 * single university ID. Counters live in PostgreSQL, so they survive restarts and are shared by every instance. They
 * are keyed by the submitted ID whether or not an account exists, so the response never reveals registration.
 * </p>
 */
@Service
public class LoginThrottleService {

    private final LoginThrottleRepository repository;
    private final LoginThrottleProperties properties;
    private final UserRepository userRepository;
    private final AuditService audit;
    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param repository stores failure counts and blocks
     * @param properties failure limit, window, and block length
     * @param userRepository resolves the target role for audit visibility
     * @param audit records failed and blocked sign-ins
     */
    @Autowired
    public LoginThrottleService(LoginThrottleRepository repository, LoginThrottleProperties properties,
                                UserRepository userRepository, AuditService audit) {
        this(repository, properties, userRepository, audit, Clock.systemUTC());
    }

    /** Test seam with an explicit clock. */
    LoginThrottleService(LoginThrottleRepository repository, LoginThrottleProperties properties,
                         UserRepository userRepository, AuditService audit, Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.userRepository = userRepository;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * Refuses the attempt before any password work when the ID is blocked.
     *
     * @param universityId the submitted university ID
     * @throws LoginThrottledException if the ID is blocked, with the seconds left
     */
    @Transactional(readOnly = true)
    public void requireNotBlocked(String universityId) {
        Instant now = clock.instant();
        repository.activeBlockEnd(universityId, now).ifPresent(end -> {
            // Round up so the client never retries a moment before the block ends.
            long seconds = (Duration.between(now, end).toMillis() + 999) / 1000;
            throw new LoginThrottledException(seconds);
        });
    }

    /**
     * Counts a failed sign-in, audits it, and audits the start of a block. The audit actor is the submitted ID,
     * because the request carries no authenticated identity.
     *
     * @param universityId the submitted university ID
     */
    @Transactional
    public void recordFailure(String universityId) {
        Instant now = clock.instant();
        boolean blockStarted = repository.recordFailure(universityId, now,
                now.minusSeconds(properties.windowSeconds()), properties.maxFailures(),
                now.plusSeconds(properties.blockSeconds()));
        // Unknown IDs have no role; those events are visible to the librarian only.
        UserRole targetRole = userRepository.findByUniversityId(universityId).map(User::getUserRole).orElse(null);
        audit.record(AuditAction.LOGIN_FAILED, AuditEntityType.USER, universityId, targetRole);
        if (blockStarted) {
            audit.record(AuditAction.LOGIN_BLOCKED, AuditEntityType.USER, universityId, targetRole);
        }
    }

    /**
     * Forgets earlier failures after a successful sign-in.
     *
     * @param universityId the authenticated university ID
     */
    @Transactional
    public void recordSuccess(String universityId) {
        repository.clear(universityId);
    }

    /** Removes expired rows every ten minutes so failed guesses at unused IDs do not accumulate. */
    @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT10M")
    @Transactional
    public void purgeExpired() {
        Instant now = clock.instant();
        repository.purgeExpired(now.minusSeconds(properties.windowSeconds()), now);
    }
}
