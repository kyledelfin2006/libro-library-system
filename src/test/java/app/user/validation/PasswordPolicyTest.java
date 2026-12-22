package app.user.validation;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Pins which composition-valid passwords the guessability check refuses. */
class PasswordPolicyTest {

    private static final String ID = "2025-4321";
    private static final String EMAIL = "alex.rivera@example.edu";

    @ParameterizedTest
    @ValueSource(strings = {"Password1!", "P@ssword123", "P4ssw0rd!", "Summer2025!", "Qwerty123!", "Welcome#1", "Library2026!",
            "Xx2025-4321!", "Ab20254321!", "Alex.Rivera9!"})
    void refusesCommonWordsAndPersonalDetails(String password) {
        assertThat(PasswordPolicy.weakness(password, ID, EMAIL)).isPresent();
    }

    @ParameterizedTest
    @CsvSource({"DemoPatron@2026", "GoodPassword1!", "E2e-Journey-1!x", "Tr0ub4dor&3x"})
    void acceptsPasswordsThatAreNotCommonOrPersonal(String password) {
        assertThat(PasswordPolicy.weakness(password, ID, EMAIL)).isEmpty();
    }
}
