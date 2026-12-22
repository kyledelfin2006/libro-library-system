package app.global.web;

import java.io.IOException;

/** Raised while reading a request body that grows past the configured limit; mapped to 413. */
public class RequestBodyTooLargeException extends IOException {

    /** Creates the exception with a client-safe message. */
    public RequestBodyTooLargeException() {
        super("Request body is too large");
    }
}
