package app.global.validation;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for the {@link PlainText} constraint. */
class PlainTextValidatorTest {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    private record Single(@PlainText String value) { }

    private record Multi(@PlainText(allowLineBreaks = true) String value) { }

    private static int violations(Object bean) {
        return VALIDATOR.validate(bean).size();
    }

    @Test
    void acceptsOrdinaryTextIncludingPunctuationAndUnicode() {
        assertEquals(0, violations(new Single("Clean Code: A Handbook (2nd ed.) & Café — Ñandú")));
        assertEquals(0, violations(new Single(null)));
        assertEquals(0, violations(new Single("")));
    }

    @Test
    void rejectsAngleBrackets() {
        assertEquals(1, violations(new Single("<script>alert(1)</script>")));
        assertEquals(1, violations(new Single("a > b")));
        assertEquals(1, violations(new Single("<img src=x onerror=alert(1)>")));
    }

    @Test
    void rejectsControlCharactersUnlessLineBreaksAreAllowed() {
        assertEquals(1, violations(new Single("line\nbreak")));
        assertEquals(1, violations(new Single("nul\u0000byte")));
        assertEquals(0, violations(new Multi("line one\r\nline two\tindented")));
        assertEquals(1, violations(new Multi("bell\u0007")));
    }

    @Test
    void multilineStillRejectsMarkup() {
        assertEquals(1, violations(new Multi("fine\n<b>bold</b>")));
    }

    @Test
    void reportsTheClientFacingMessage() {
        String message = VALIDATOR.validate(new Single("<x>")).iterator().next().getMessage();
        assertTrue(message.contains("plain text"));
    }
}
