package com.veteransconnect.dto;

import com.veteransconnect.validation.BcryptPassword;
import com.veteransconnect.validation.EmailIdentity;

import com.veteransconnect.model.enums.BranchOfService;
import jakarta.validation.constraints.*;

public record UserRegistrationRequest(

    @NotBlank(message = "Email is required")
    @Size(max = 255)
    @Email(message = "Must be a valid email address")
    String email,

    @NotBlank(message = "First name is required")
    @Size(max = 255)
    String firstName,

    @NotBlank(message = "Last name is required")
    @Size(max = 255)
    String lastName,

    @NotNull(message = "Branch of Service is required")
    BranchOfService branchOfService,

    @NotBlank(message = "Zip code is required")
    @Pattern(regexp = "\\d{5}", message = "Zip code must be exactly 5 digits")
    String zipCode,

    @NotBlank(message = "Password is required")
    @Size(min = 8, message = "Password must be at least 8 characters")
    @BcryptPassword
    String password,
    @Size(max = 43) String token

) {
    public UserRegistrationRequest(String email, String firstName, String lastName, BranchOfService branch,
                                   String zip, String password) {
        this(email, firstName, lastName, branch, zip, password, null);
    }

    public UserRegistrationRequest {
        email = EmailIdentity.canonical(email);
    }

    @Override
    public String toString() {
        return "UserRegistrationRequest[redacted]";
    }
}
