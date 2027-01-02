package com.veteransconnect.dto;

import com.veteransconnect.model.enums.ResourceCategory;
import com.veteransconnect.validation.HttpWebsite;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Pattern;

/**
 * Request body for saving a resource to the veteran's personal library.
 */
public record SaveResourceRequest(

        @NotBlank(message = "External ID is required")
        @Size(max = 255)
        String externalId,

        @NotBlank(message = "Source API is required")
        @Pattern(regexp = "VA_FACILITIES", message = "Choose a supported resource source")
        String sourceApi,

        @NotBlank(message = "Resource name is required")
        @Size(max = 255)
        String name,

        @Size(max = 10000)
        String description,

        @NotNull(message = "Category is required")
        ResourceCategory category,

        @Size(max = 20)
        String phone,
        @HttpWebsite
        @Size(max = 255)
        String website,
        @Size(max = 255)
        String address,
        @Size(max = 100)
        String city,
        @Pattern(regexp = "[A-Z]{2}", message = "Use a two-letter state code")
        String state,
        @Pattern(regexp = "[0-9]{5}(-[0-9]{4})?", message = "Use a ZIP or ZIP+4 code")
        String zipCode,

        @Size(max = 5000, message = "Notes cannot exceed 5000 characters")
        String notes

) {
    @Override public String toString() { return "SaveResourceRequest[redacted]"; }
}
