package com.veteransconnect.service;

import com.veteransconnect.dto.UserRegistrationRequest;
import com.veteransconnect.dto.UserResponse;
import com.veteransconnect.exception.DuplicateEmailException;
import com.veteransconnect.exception.UserNotFoundException;
import com.veteransconnect.model.User;
import com.veteransconnect.model.enums.BranchOfService;
import com.veteransconnect.repository.UserRepository;
import com.veteransconnect.validation.EmailIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Handles business logic for user operations.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class UserServiceImpl implements UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    @Override
    public Registration registerUser(UserRegistrationRequest request) {
        if (request.branchOfService() == null) {
            throw new IllegalArgumentException("Invalid branch of service");
        }

        // Perform the same password hashing work before the duplicate check.
        User user = mapToEntity(request);
        if (userRepository.existsByEmail(request.email())) {
            throw new DuplicateEmailException("Email already registered");
        }

        User savedUser = userRepository.saveAndFlush(user);
        return new Registration(mapToResponse(savedUser), savedUser.getSessionVersion());
    }

    @Override
    @Transactional(readOnly = true)
    public UserResponse getUserById(UUID id) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new UserNotFoundException("User not found"));
        return mapToResponse(user);
    }

    @Override
    @Transactional(readOnly = true)
    public UserResponse getUserByEmail(String email) {
        User user = userRepository.findByEmail(EmailIdentity.canonical(email))
                .orElseThrow(() -> new UserNotFoundException("User not found"));
        return mapToResponse(user);
    }

    @Override
    @Transactional(readOnly = true)
    public List<UserResponse> getUsersByBranch(BranchOfService branch) {
        return userRepository.findByBranchOfService(branch).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<UserResponse> getUsersByZipCode(String zipCode) {
        return userRepository.findByZipCode(zipCode).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    private UserResponse mapToResponse(User user) {
        return UserResponse.from(user);
    }

    private User mapToEntity(UserRegistrationRequest request) {
        return User.builder()
                .email(request.email())
                .emailVerified(true)
                .firstName(request.firstName())
                .lastName(request.lastName())
                .branchOfService(request.branchOfService())
                .zipCode(request.zipCode())
                .passwordHash(passwordEncoder.encode(request.password()))
                .build();
    }
}
