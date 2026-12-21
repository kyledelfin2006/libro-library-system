package app.global.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a free-text field as plain text: it must not contain angle brackets or control characters.
 * <p>
 * The API stores and returns text exactly as written and relies on clients to encode it on output. Rejecting markup
 * characters at the boundary keeps a stored value from becoming script if any client ever renders it as HTML (an
 * export, an email template, a rich-text view). A {@code null} value is valid; combine with {@code @NotBlank} when the
 * field is required.
 * </p>
 */
@Documented
@Constraint(validatedBy = PlainTextValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface PlainText {

    /** @return the client-facing validation message */
    String message() default "Must be plain text without < or > characters";

    /** @return true when line breaks and tabs are allowed, as in a multi-line description */
    boolean allowLineBreaks() default false;

    /** @return the validation groups (required by Jakarta Validation) */
    Class<?>[] groups() default {};

    /** @return the validation payload (required by Jakarta Validation) */
    Class<? extends Payload>[] payload() default {};
}
