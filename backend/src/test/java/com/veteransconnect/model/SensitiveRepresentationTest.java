package com.veteransconnect.model;

import com.veteransconnect.dto.LoginRequest;
import com.veteransconnect.dto.UserRegistrationRequest;
import com.veteransconnect.model.enums.BranchOfService;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SensitiveRepresentationTest {
    @Test
    void credentialRecordsDoNotRenderAnySubmittedFields() {
        var login = new LoginRequest("marker@example.test", "password-marker");
        var registration = new UserRegistrationRequest(login.email(), "First", "Last",
                BranchOfService.ARMY, "12345", login.password());

        assertThat(login.toString()).isEqualTo("LoginRequest[redacted]");
        assertThat(registration.toString()).isEqualTo("UserRegistrationRequest[redacted]");
    }

    @Test
    void entitiesAndBuildersOmitAllFieldsIncludingNestedOwners() {
        var owner = User.builder().id(UUID.randomUUID()).email("marker@example.test")
                .zipCode("12345").passwordHash("hash-marker");
        var resource = SavedResource.builder().id(UUID.randomUUID()).user(owner.build())
                .name("resource-marker").notes("private-note-marker");

        assertThat(owner.toString()).isEqualTo("UserBuilder[redacted]");
        assertThat(owner.build().toString()).isEqualTo("User()");
        assertThat(resource.toString()).isEqualTo("SavedResourceBuilder[redacted]");
        assertThat(resource.build().toString()).isEqualTo("SavedResource()");
    }
}
