package app.auth.exception;

/**
 * Thrown when a university ID has too many recent failed sign-ins. It maps to 429 with {@code Retry-After}, and is
 * raised the same way whether or not the ID belongs to an account.
 */
public class LoginThrottledException extends RuntimeException {

    private final long retryAfterSeconds;

    /**
     * Creates the exception.
     *
     * @param retryAfterSeconds whole seconds until the ID may try again, at least one
     */
    public LoginThrottledException(long retryAfterSeconds) {
        super("Too many failed sign-in attempts for this account");
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    /** @return whole seconds until the ID may try again */
    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
