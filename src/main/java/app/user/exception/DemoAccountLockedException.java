package app.user.exception;

import app.global.exception.InvalidRequestException;

/** Thrown when an owner tries to change, or delete, a public demo account whose password is published. */
public class DemoAccountLockedException extends InvalidRequestException {

    /** Creates the exception with its stable client code. */
    public DemoAccountLockedException() {
        super("Public demo accounts cannot be changed or deleted", "DEMO_ACCOUNT_LOCKED");
    }
}
