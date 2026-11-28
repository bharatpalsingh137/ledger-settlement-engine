package com.example.ledger.service;

import com.example.ledger.domain.AppUser;
import com.example.ledger.domain.UserRole;
import com.example.ledger.dto.AuthResponse;
import com.example.ledger.dto.LoginRequest;
import com.example.ledger.dto.RegisterRequest;
import com.example.ledger.dto.UserInfo;
import com.example.ledger.exception.DuplicateResourceException;
import com.example.ledger.repository.AppUserRepository;
import com.example.ledger.security.JwtTokenProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

@Service
public class AuthService {

    private final AppUserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider tokenProvider;

    public AuthService(AppUserRepository userRepository, PasswordEncoder passwordEncoder,
                       JwtTokenProvider tokenProvider) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.tokenProvider = tokenProvider;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        String username = request.username().trim();
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        if (userRepository.existsByUsername(username)) {
            throw new DuplicateResourceException("Username already taken: " + username);
        }
        if (userRepository.existsByEmail(email)) {
            throw new DuplicateResourceException("Email already registered: " + email);
        }
        AppUser user = userRepository.save(
                new AppUser(username, email, passwordEncoder.encode(request.password()), UserRole.ROLE_USER));
        return toResponse(user);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        AppUser user = userRepository.findByUsername(request.username().trim())
                .orElseThrow(() -> new BadCredentialsException("Invalid username or password"));
        if (!user.isEnabled() || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new BadCredentialsException("Invalid username or password");
        }
        return toResponse(user);
    }

    private AuthResponse toResponse(AppUser user) {
        String token = tokenProvider.generateToken(user.getUsername(), List.of(user.getRole().name()));
        return new AuthResponse(token, "Bearer", tokenProvider.getExpirationSeconds(), UserInfo.from(user));
    }
}
