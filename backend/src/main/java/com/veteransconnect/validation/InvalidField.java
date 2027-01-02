package com.veteransconnect.validation;

/** Only pass a server-defined field name. Never retain the rejected value. */
public class InvalidField extends RuntimeException {
    public final String field;

    public InvalidField(String field) {
        this.field = field;
    }
}
