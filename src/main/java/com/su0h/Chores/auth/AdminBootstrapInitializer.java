package com.su0h.Chores.auth;

import com.su0h.Chores.auth.entities.AdminUser;
import com.su0h.Chores.auth.repositories.AdminUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;

@Component
public class AdminBootstrapInitializer implements ApplicationRunner {
    private static final Logger logger = LoggerFactory.getLogger(AdminBootstrapInitializer.class);

    private final AuthProperties authProperties;
    private final AdminUserRepository adminUserRepository;
    private final PasswordEncoder passwordEncoder;

    public AdminBootstrapInitializer(
            AuthProperties authProperties,
            AdminUserRepository adminUserRepository,
            PasswordEncoder passwordEncoder
    ) {
        this.authProperties = authProperties;
        this.adminUserRepository = adminUserRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        AuthProperties.Local local = authProperties.getLocal();
        if (!local.isEnabled()) {
            throw new IllegalStateException(
                    "Fail-closed auth config: local login (AUTH_LOCAL_ENABLED=true) must be enabled."
            );
        }

        if (adminUserRepository.count() > 0) {
            return;
        }

        String rawUsername = local.getBootstrapUsername();
        String rawPassword = local.getBootstrapPassword();
        String rawHash = local.getBootstrapPasswordHash();

        boolean hasUser = AuthProperties.isNotBlank(rawUsername);
        boolean hasPassword = AuthProperties.isNotBlank(rawPassword);
        boolean hasHash = AuthProperties.isNotBlank(rawHash);

        if (!hasUser || (!hasPassword && !hasHash)) {
            throw new IllegalStateException(
                    "Bootstrap requires ADMIN_BOOTSTRAP_USERNAME and either ADMIN_BOOTSTRAP_PASSWORD or ADMIN_BOOTSTRAP_PASSWORD_HASH."
            );
        }

        String username = rawUsername.trim().toLowerCase(Locale.ROOT);
        String encodedHash;
        if (hasHash) {
            String trimmedHash = rawHash.trim();
            if (!trimmedHash.startsWith("{argon2}") && !trimmedHash.startsWith("{bcrypt}")) {
                throw new IllegalStateException(
                        "ADMIN_BOOTSTRAP_PASSWORD_HASH must start with '{argon2}' or '{bcrypt}'."
                );
            }
            encodedHash = trimmedHash;
        } else {
            if (rawPassword.length() < 12) {
                throw new IllegalStateException("ADMIN_BOOTSTRAP_PASSWORD must be at least 12 characters long.");
            }
            encodedHash = passwordEncoder.encode(rawPassword);
        }

        Instant now = Instant.now();
        adminUserRepository.save(new AdminUser(username, encodedHash, now));
        logger.info("Bootstrapped initial local admin account '{}'.", username);
    }
}
