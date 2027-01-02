package com.veteransconnect.validation;

import java.util.Locale;

public final class EmailIdentity {
    private EmailIdentity() {}

    public static String canonical(String email) {
        return email == null ? null : email.strip().toLowerCase(Locale.ROOT);
    }
}
