package app.user.dto;

import app.global.validation.PlainText;
import app.user.entity.enums.UserCourse;
import app.user.entity.enums.UserITMajor;
import app.user.entity.enums.UserRole;
import app.user.validation.PasswordPolicy;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter @Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@Schema(description = "Account creation request. Students require a course and IT students require a major; faculty and library staff must leave course and major null.")
public class UserCreateRequestDTO {

    @NotBlank(message = "University ID is required")
    @Pattern(
            regexp = "\\d{4}-\\d{4}",
            message = "University ID must follow the format 2025-4321"
    )
    @Schema(description = "University ID in ####-#### format.", example = "2025-4321")
    private String universityId;

    @NotBlank(message = "Password cannot be null")
    @Pattern(
            regexp = PasswordPolicy.PASSWORD_REGEX,
            message = PasswordPolicy.PASSWORD_REQUIREMENTS_MESSAGE
    )
    @Schema(description = "Password meeting the 8–72 character complexity policy and 72 UTF-8 byte BCrypt limit. Never returned by the API.", accessMode = Schema.AccessMode.WRITE_ONLY)
    private String password;

    @NotBlank(message = "First name is required")
    @Size(max = 50)
    @Schema(example = "Alex")
    @PlainText
    private String firstName;

    @NotBlank(message = "Last name is required")
    @Size(max = 50)
    @Schema(example = "Rivera")
    @PlainText
    private String lastName;

    @Size(max = 1, message = "Middle initial must be one character")
    @Schema(description = "Optional middle initial.", example = "M")
    @PlainText
    private String middleInitial;

    @NotBlank(message = "Email is required")
    @Email(message = "Email must be valid")
    @Size(max = 150, message = "Email must not exceed 150 characters")
    @Schema(example = "alex.rivera@example.edu")
    private String email;

    @Schema(description = "Ignored by account-creation endpoints; each route assigns its fixed role. Only the librarian can create faculty or library assistant accounts.")
    private UserRole userRole;

    @Schema(description = "Required for students. Allowed values are IT, EMC, and IS.")
    private UserCourse userCourse;

    @Schema(description = "Required for IT students and omitted for all other users. Allowed values are SE, SMBPO, IST, and HN.")
    private UserITMajor major;

}
