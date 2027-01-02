package com.veteransconnect.security;

import com.veteransconnect.model.User;
import com.veteransconnect.repository.UserRepository;
import com.veteransconnect.validation.EmailIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

/**
 * Loads application users for Spring Security authentication.
 */
@Service
@RequiredArgsConstructor
public class CustomUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;

    @Override
    public UserDetails loadUserByUsername(String email) throws UsernameNotFoundException {
        User user = userRepository.findByEmail(EmailIdentity.canonical(email))
                .orElseThrow(() -> new UsernameNotFoundException(
                        "Invalid email or password"
                ));

        return org.springframework.security.core.userdetails.User.builder()
                .username(user.getEmail())
                .password(user.getPasswordHash())
                .roles("VETERAN")
                .build();
    }
}
