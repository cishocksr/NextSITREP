package com.veteransconnect.security;

/** Implementations must use a pinned origin, no tracking, finite timeouts and no payload logging. */
public interface AccountMail {
    void deliver(String recipient, AccountLinks.Purpose purpose, String fragment);
}
