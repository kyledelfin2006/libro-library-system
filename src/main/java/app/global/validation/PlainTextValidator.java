package app.global.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/** Validates {@link PlainText}: rejects {@code <}, {@code >}, and control characters. */
public class PlainTextValidator implements ConstraintValidator<PlainText, CharSequence> {

    private boolean allowLineBreaks;

    @Override
    public void initialize(PlainText annotation) {
        this.allowLineBreaks = annotation.allowLineBreaks();
    }

    /**
     * Checks every character of the value.
     *
     * @param value the submitted text, or null when the field was omitted
     * @param context the validation context (unused)
     * @return true when the value is null or contains no markup or control characters
     */
    @Override
    public boolean isValid(CharSequence value, ConstraintValidatorContext context) {
        // Absence is the job of @NotBlank / @NotNull, not of this constraint.
        if (value == null) {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            // Angle brackets are the only way to open an HTML tag.
            if (c == '<' || c == '>') {
                return false;
            }
            // Control characters hide content or break logs; only line breaks and tabs may be allowed explicitly.
            if (Character.isISOControl(c) && !(allowLineBreaks && (c == '\n' || c == '\r' || c == '\t'))) {
                return false;
            }
        }
        return true;
    }
}
