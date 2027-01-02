package com.veteransconnect.security;

import com.veteransconnect.model.User;
import org.springframework.security.core.authority.AuthorityUtils;

/** Capture the version with the exact credential used by the password verifier. */
public final class SessionPrincipal extends org.springframework.security.core.userdetails.User {
    private final long version;

    public SessionPrincipal(User user) {
        super(user.getEmail(), user.getPasswordHash(), AuthorityUtils.createAuthorityList("ROLE_VETERAN"));
        version = user.getSessionVersion();
    }

    public long version() { return version; }

    @Override public String toString() { return "SessionPrincipal[redacted]"; }
}
