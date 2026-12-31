package com.su0h.Chores.auth;

import com.su0h.Chores.auth.entities.AdminUser;
import com.su0h.Chores.auth.repositories.AdminUserRepository;
import com.su0h.Chores.exceptions.BadRequestException;
import com.su0h.Chores.exceptions.ForbiddenException;
import com.su0h.Chores.exceptions.ResourceNotFoundException;
import com.su0h.Chores.exceptions.UnauthorizedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

@Service
public class LocalAuthService {
    private static final Logger logger = LoggerFactory.getLogger(LocalAuthService.class);
    private static final String INVALID_CREDENTIALS_MSG = "Invalid username or password";

    private final AuthProperties authProperties;
    private final AdminUserRepository adminUserRepository;
    private final PasswordEncoder passwordEncoder;
    private final LoginRateLimiter loginRateLimiter;
    private final RefreshTokenService refreshTokenService;
    private final String dummyHash;

    public LocalAuthService(
            AuthProperties authProperties,
            AdminUserRepository adminUserRepository,
            PasswordEncoder passwordEncoder,
            LoginRateLimiter loginRateLimiter,
            RefreshTokenService refreshTokenService
    ) {
        this.authProperties = authProperties;
        this.adminUserRepository = adminUserRepository;
        this.passwordEncoder = passwordEncoder;
        this.loginRateLimiter = loginRateLimiter;
        this.refreshTokenService = refreshTokenService;
        // Computed once so unknown-username requests pay the same Argon2id verification cost.
        this.dummyHash = passwordEncoder.encode("chores-dummy-password-timing-equalizer");
    }

    @Transactional(noRollbackFor = UnauthorizedException.class)
    public AuthenticatedIdentity authenticate(String rawUsername, String rawPassword, String ipAddress) {
        if (!authProperties.getLocal().isEnabled()) {
            throw new ForbiddenException("Local password login is disabled");
        }

        loginRateLimiter.checkAndRecord(ipAddress);

        String username = rawUsername == null ? "" : rawUsername.trim().toLowerCase(Locale.ROOT);
        String password = rawPassword == null ? "" : rawPassword;
        Instant now = Instant.now();

        Optional<AdminUser> maybeUser = adminUserRepository.findByUsernameIgnoreCase(username);
        if (maybeUser.isEmpty()) {
            passwordEncoder.matches(password, dummyHash);
            throw new UnauthorizedException(INVALID_CREDENTIALS_MSG);
        }

        AdminUser user = maybeUser.get();
        if (!user.isEnabled()) {
            passwordEncoder.matches(password, dummyHash);
            throw new UnauthorizedException(INVALID_CREDENTIALS_MSG);
        }

        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
            passwordEncoder.matches(password, dummyHash);
            logger.warn("Rejected login attempt for locked admin account '{}' until {}.",
                    user.getUsername(), user.getLockedUntil());
            throw new UnauthorizedException(INVALID_CREDENTIALS_MSG);
        }

        boolean matches = passwordEncoder.matches(password, user.getPasswordHash());
        if (!matches) {
            int failures = user.getFailedAttempts() + 1;
            user.setFailedAttempts(failures);
            user.setUpdatedAt(now);
            if (failures >= authProperties.getLocal().getMaxFailedAttempts()) {
                user.setLockedUntil(now.plus(Duration.ofMinutes(authProperties.getLocal().getLockoutMinutes())));
                logger.warn("Admin account '{}' locked until {} after {} failed attempts.",
                        user.getUsername(), user.getLockedUntil(), failures);
            }
            adminUserRepository.save(user);
            throw new UnauthorizedException(INVALID_CREDENTIALS_MSG);
        }

        user.setFailedAttempts(0);
        user.setLockedUntil(null);
        user.setUpdatedAt(now);
        adminUserRepository.save(user);
        loginRateLimiter.clear(ipAddress);

        return AuthenticatedIdentity.admin("local:" + user.getId(), user.getUsername(), "local");
    }

    @Transactional
    public void changePassword(String subject, String currentPassword, String newPassword) {
        if (subject == null || !subject.startsWith("local:")) {
            throw new ForbiddenException("Password change is only available for local accounts");
        }
        Long userId;
        try {
            userId = Long.parseLong(subject.substring("local:".length()));
        } catch (NumberFormatException ex) {
            throw new UnauthorizedException("Invalid user identity");
        }

        AdminUser user = adminUserRepository.findById(userId)
                .orElseThrow(() -> new UnauthorizedException("Admin account not found"));

        if (!passwordEncoder.matches(currentPassword, user.getPasswordHash())) {
            throw new UnauthorizedException("Current password is incorrect");
        }
        if (newPassword == null || newPassword.length() < 12) {
            throw new BadRequestException("New password must be at least 12 characters long");
        }
        if (passwordEncoder.matches(newPassword, user.getPasswordHash())) {
            throw new BadRequestException("New password must be different from the current password");
        }

        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setUpdatedAt(Instant.now());
        adminUserRepository.save(user);

        refreshTokenService.revokeAllForSubject(subject);
        logger.info("Password changed for local admin '{}'; revoked all active refresh sessions.", user.getUsername());
    }

    @Transactional
    public void setUserEnabled(Long userId, boolean enabled) {
        AdminUser user = adminUserRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Admin account not found with ID: " + userId));

        user.setEnabled(enabled);
        user.setUpdatedAt(Instant.now());
        adminUserRepository.save(user);

        if (!enabled) {
            refreshTokenService.revokeAllForSubject("local:" + user.getId());
            logger.info("Disabled local admin '{}' and revoked all active refresh sessions.", user.getUsername());
        } else {
            logger.info("Enabled local admin '{}'.", user.getUsername());
        }
    }
}
