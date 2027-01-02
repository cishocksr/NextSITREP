package com.veteransconnect.validation;

import com.veteransconnect.dto.*;
import com.veteransconnect.model.enums.BranchOfService;
import com.veteransconnect.model.enums.ResourceCategory;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.assertj.core.api.Assertions.*;

class InputBoundaryTest {
    private static final jakarta.validation.Validator validator =
            Validation.buildDefaultValidatorFactory().getValidator();

    private UserRegistrationRequest registration(String password) {
        return new UserRegistrationRequest(" Pat+tag@Example.TEST ", "O’Neil-José", "陳",
                BranchOfService.ARMY, "12345", password);
    }

    @Test
    void bcryptCompatibilityAndCanonicalIdentity() {
        var encoder = new BCryptPasswordEncoder();
        for (String password : new String[]{"a".repeat(72), "é".repeat(36), "🎯".repeat(18), "  secret  "}) {
            var request = registration(password);
            assertThat(validator.validate(request)).isEmpty();
            assertThat(request.password()).isEqualTo(password);
            assertThat(request.email()).isEqualTo("pat+tag@example.test");
            assertThat(encoder.matches(password, encoder.encode(request.password()))).isTrue();
            assertThat(request.toString()).doesNotContain(password, request.email());
            assertThat(validator.validate(registration(password + "x".repeat(73 - password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length))))
                    .extracting(v -> v.getPropertyPath().toString()).containsExactly("password");
        }
        assertThat(validator.validate(new LoginRequest(" Test@example.test ", "short"))).isEmpty();
        assertThat(validator.validate(new LoginRequest("test@example.test", "é".repeat(37)))).hasSize(1);
        assertThatThrownBy(() -> encoder.encode("a".repeat(73))).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"firstName", "lastName", "email"})
    void accountLengths(String field) {
        String value = field.equals("email") ? "a@" + ("b".repeat(62) + ".").repeat(3) + "c".repeat(63) + "x" : "a".repeat(255);
        assertThat(validator.validateValue(UserRegistrationRequest.class, field, value + "x")).isNotEmpty();
        if (!field.equals("email")) assertThat(validator.validateValue(UserRegistrationRequest.class, field, value)).isEmpty();
    }

    @Test
    void onlyExpectedUniqueConstraintsAreConflicts() {
        var handler = new com.veteransconnect.exception.GlobalExceptionHandler();
        for (String constraint : new String[]{"uq_users_email", "uq_saved_resource_user_external", "unknown"}) {
            var cause = new org.hibernate.exception.ConstraintViolationException("private-marker",
                    new java.sql.SQLException("private-marker", "23505"), constraint);
            var response = handler.conflict(new org.springframework.dao.DataIntegrityViolationException("private-marker", cause));
            assertThat(response.getStatusCode().value()).isEqualTo(constraint.equals("unknown") ? 500 : 409);
            assertThat(response.getBody().toString()).doesNotContain("private-marker", constraint, "23505");
        }
    }

    @Test
    void savedFieldsMatchStorageAndNotesStayPrivate() {
        var valid = new SaveResourceRequest("a".repeat(255), "VA_FACILITIES", "n".repeat(255), "d".repeat(10000),
                ResourceCategory.HEALTHCARE, "1".repeat(20), "https://example.test", "a".repeat(255),
                "c".repeat(100), "VA", "12345-6789", "n".repeat(5000));
        assertThat(validator.validate(valid)).isEmpty();
        var invalid = new SaveResourceRequest("a".repeat(256), "OTHER", "n".repeat(256), "d".repeat(10001),
                null, "1".repeat(21), "javascript:marker", "a".repeat(256), "c".repeat(101), "1!", "123",
                "n".repeat(5001));
        assertThat(validator.validate(invalid)).extracting(v -> v.getPropertyPath().toString())
                .containsExactlyInAnyOrder("externalId","sourceApi","name","description","category","phone",
                        "website","address","city","state","zipCode","notes");
        assertThat(invalid.toString()).doesNotContain("marker");
        assertThat(new UpdateNotesRequest("private-marker").toString()).doesNotContain("private-marker");
    }
}
