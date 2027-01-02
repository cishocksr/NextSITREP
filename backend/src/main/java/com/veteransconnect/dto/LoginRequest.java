package com.veteransconnect.dto;

import com.veteransconnect.validation.BcryptPassword;
import com.veteransconnect.validation.EmailIdentity;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.NotBlank;

public record LoginRequest(

        @NotBlank(message = "Email is required")
        @Size(max = 255)
        @Email(message = "Must be a valid email address")
        String email,

        @NotBlank(message = "Password is required")
        @BcryptPassword
        String password

) {
    public LoginRequest {
        email = EmailIdentity.canonical(email);
    }

    @Override
    public String toString() {
        return "LoginRequest[redacted]";
    }
}
