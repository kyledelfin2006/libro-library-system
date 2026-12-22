package app.user.validation;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Shared password-validation rules for user creation and password changes.
 */
public final class PasswordPolicy {

    /**
     * Requires a password of 8 to 72 characters containing an uppercase
     * letter, a lowercase letter, a digit, and a non-whitespace symbol. Each
     * lookahead checks for one required character type before the final length
     * check accepts the complete password. The upper bound limits unnecessary
     * BCrypt work; {@link #isWithinBcryptByteLimit(String)} separately enforces
     * BCrypt's actual UTF-8 input boundary.
     */
    public static final String PASSWORD_REGEX =
            "^(?=.*[A-Z])(?=.*[a-z])(?=.*\\d)(?=.*[^A-Za-z0-9\\s]).{8,72}$";

    /** Maximum password length accepted before BCrypt processing. */
    public static final int MAX_PASSWORD_LENGTH = 72;

    /** Maximum UTF-8 byte length accepted by BCrypt. */
    public static final int MAX_BCRYPT_PASSWORD_BYTES = 72;

    /** Plain-language validation feedback shared by all password inputs. */
    public static final String PASSWORD_REQUIREMENTS_MESSAGE =
            "Password must be 8 to 72 characters and include uppercase and lowercase "
                    + "letters, a number, and a symbol";

    /**
     * Checks the encoded password size before passing the value to BCrypt.
     *
     * @param password raw password value
     * @return true when the UTF-8 input is within BCrypt's 72-byte boundary
     */
    public static boolean isWithinBcryptByteLimit(String password) {
        return password != null
                && password.getBytes(StandardCharsets.UTF_8).length <= MAX_BCRYPT_PASSWORD_BYTES;
    }

    /** Common base words, loaded once from {@code security/common-password-words.txt}. */
    private static final Set<String> COMMON_WORDS = loadCommonWords();

    /** Shortest email local part treated as personal information inside a password. */
    private static final int MIN_PERSONAL_FRAGMENT = 4;

    /**
     * Rejects passwords that meet the composition rule but are still easy to guess.
     * <p>
     * Composition rules alone accept {@code Password1!} or {@code Summer2025!}. A password is refused when its letters,
     * lower-cased, form a common word from the bundled list, or when it contains the account's university ID (with or
     * without the dash) or email local part. An email local part shorter than four characters is ignored, so a short
     * address does not block unrelated passwords. Names are not checked: short or common names would refuse ordinary
     * passwords, and the common-word list already covers the dictionary case.
     * </p>
     *
     * @param password the candidate password, already checked against {@link #PASSWORD_REGEX}
     * @param universityId the account's university ID, or {@code null}
     * @param email the account's email, or {@code null}
     * @return a client-safe reason when the password is too guessable, otherwise empty
     */
    public static Optional<String> weakness(String password, String universityId, String email) {
        if (password == null) {
            return Optional.empty();
        }
        String lower = password.toLowerCase(Locale.ROOT);
        // Strip digits and symbols, so padding a dictionary word does not make it strong. Also try the word with
        // common look-alike substitutions undone (P@ssw0rd), since a substitution does not make it harder to guess.
        String letters = lower.replaceAll("[^\\p{L}]", "");
        // Trim the digits and symbols padding either end first, so trailing "123!" is not read as letters.
        String core = lower.replaceAll("^[^\\p{L}]+|[^\\p{L}]+$", "");
        String unsubstituted = undoSubstitutions(core).replaceAll("[^\\p{L}]", "");
        if (COMMON_WORDS.contains(letters) || COMMON_WORDS.contains(unsubstituted)) {
            return Optional.of("Password is too common. Avoid simple words padded with numbers or symbols.");
        }
        String emailLocal = email == null ? null : email.split("@", 2)[0];
        String compactId = universityId == null ? null : universityId.replace("-", "");
        boolean containsId = Stream.of(universityId, compactId)
                .filter(Objects::nonNull)
                .anyMatch(id -> lower.contains(id.trim()));
        boolean containsEmail = emailLocal != null
                && emailLocal.trim().length() >= MIN_PERSONAL_FRAGMENT
                && lower.contains(emailLocal.trim().toLowerCase(Locale.ROOT));
        return containsId || containsEmail
                ? Optional.of("Password must not contain your university ID or email.")
                : Optional.empty();
    }

    /** Maps the usual look-alike digits and symbols back to letters: @ and 4 to a, 0 to o, 1 and ! to i, and so on. */
    private static String undoSubstitutions(String lower) {
        StringBuilder out = new StringBuilder(lower.length());
        for (char c : lower.toCharArray()) {
            out.append(switch (c) {
                case '@', '4' -> 'a';
                case '0' -> 'o';
                case '1', '!' -> 'i';
                case '3' -> 'e';
                case '$', '5' -> 's';
                case '7' -> 't';
                default -> c;
            });
        }
        return out.toString();
    }

    /** Reads the bundled common-word list; a missing list is a packaging fault, so startup fails loudly. */
    private static Set<String> loadCommonWords() {
        try (InputStream in = PasswordPolicy.class.getResourceAsStream("/security/common-password-words.txt")) {
            if (in == null) {
                throw new IllegalStateException("security/common-password-words.txt is missing from the classpath");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                return reader.lines()
                        .map(line -> line.trim().toLowerCase(Locale.ROOT))
                        .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                        .collect(Collectors.toUnmodifiableSet());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private PasswordPolicy() {
        // Utility class; password rules are accessed through its constants.
    }
}
