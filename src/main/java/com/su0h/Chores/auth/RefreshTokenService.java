package com.su0h.Chores.auth;

import com.su0h.Chores.auth.entities.RefreshToken;
import com.su0h.Chores.auth.repositories.RefreshTokenRepository;
import com.su0h.Chores.exceptions.UnauthorizedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseCookie;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class RefreshTokenService {
    public static final String COOKIE_PATH = "/api/v1.0/auth";
    private static final Logger logger = LoggerFactory.getLogger(RefreshTokenService.class);

    private final RefreshTokenRepository refreshTokenRepository;
    private final AuthProperties authProperties;

    public RefreshTokenService(RefreshTokenRepository refreshTokenRepository, AuthProperties authProperties) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.authProperties = authProperties;
    }

    @Transactional
    public IssuedSession createSession(AuthenticatedIdentity identity, String ipAddress, String userAgent) {
        Instant now = Instant.now();
        Duration ttl = Duration.ofDays(authProperties.getJwt().getRefreshTtlDays());
        String familyId = UUID.randomUUID().toString();
        String rawToken = TokenHashUtil.generateRandomToken(32);
        String tokenHash = TokenHashUtil.sha256Hex(rawToken);

        RefreshToken entity = new RefreshToken(
                tokenHash,
                familyId,
                identity.subject(),
                identity.username(),
                identity.authMethod(),
                now.plus(ttl),
                now,
                truncate(ipAddress, 64),
                truncate(userAgent, 255)
        );
        refreshTokenRepository.save(entity);
        return new IssuedSession(identity, rawToken, buildRefreshCookie(rawToken));
    }

    @Transactional(noRollbackFor = UnauthorizedException.class)
    public IssuedSession rotateSession(String rawToken, String ipAddress, String userAgent) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new UnauthorizedException("Missing refresh token");
        }

        String tokenHash = TokenHashUtil.sha256Hex(rawToken);
        RefreshToken existing = refreshTokenRepository.findByTokenHash(tokenHash)
                .orElseThrow(() -> new UnauthorizedException("Invalid refresh token"));

        Instant now = Instant.now();

        if (existing.getRevokedAt() != null || existing.getReplacedByHash() != null) {
            logger.warn("Refresh token reuse detected for family '{}' (subject='{}'); revoking entire family.",
                    existing.getFamilyId(), existing.getSubject());
            refreshTokenRepository.revokeFamily(existing.getFamilyId(), now);
            throw new UnauthorizedException("Session invalidated due to token reuse");
        }

        if (existing.getExpiresAt().isBefore(now)) {
            existing.setRevokedAt(now);
            refreshTokenRepository.save(existing);
            throw new UnauthorizedException("Refresh token expired");
        }

        String nextRawToken = TokenHashUtil.generateRandomToken(32);
        String nextHash = TokenHashUtil.sha256Hex(nextRawToken);
        Duration ttl = Duration.ofDays(authProperties.getJwt().getRefreshTtlDays());

        existing.setRevokedAt(now);
        existing.setReplacedByHash(nextHash);
        refreshTokenRepository.save(existing);

        RefreshToken next = new RefreshToken(
                nextHash,
                existing.getFamilyId(),
                existing.getSubject(),
                existing.getUsername(),
                existing.getAuthMethod(),
                now.plus(ttl),
                now,
                truncate(ipAddress, 64),
                truncate(userAgent, 255)
        );
        refreshTokenRepository.save(next);

        AuthenticatedIdentity identity = AuthenticatedIdentity.admin(
                existing.getSubject(),
                existing.getUsername(),
                existing.getAuthMethod()
        );
        return new IssuedSession(identity, nextRawToken, buildRefreshCookie(nextRawToken));
    }

    @Transactional
    public void revokeSession(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        String tokenHash = TokenHashUtil.sha256Hex(rawToken);
        refreshTokenRepository.findByTokenHash(tokenHash).ifPresent(token ->
                refreshTokenRepository.revokeFamily(token.getFamilyId(), Instant.now())
        );
    }

    @Transactional
    public void revokeAllForSubject(String subject) {
        refreshTokenRepository.revokeAllForSubject(subject, Instant.now());
    }

    @Scheduled(cron = "0 15 3 * * *")
    @Transactional
    public void purgeOldTokens() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(30));
        int deleted = refreshTokenRepository.deleteExpiredOrRevokedBefore(cutoff);
        if (deleted > 0) {
            logger.info("Purged {} expired/revoked refresh tokens.", deleted);
        }
    }

    public ResponseCookie buildRefreshCookie(String rawToken) {
        AuthProperties.Cookie cfg = authProperties.getCookie();
        return ResponseCookie.from(cfg.getName(), rawToken)
                .httpOnly(true)
                .secure(cfg.isSecure())
                .sameSite(cfg.getSameSite())
                .path(COOKIE_PATH)
                .maxAge(Duration.ofDays(authProperties.getJwt().getRefreshTtlDays()))
                .build();
    }

    public ResponseCookie buildClearRefreshCookie() {
        AuthProperties.Cookie cfg = authProperties.getCookie();
        return ResponseCookie.from(cfg.getName(), "")
                .httpOnly(true)
                .secure(cfg.isSecure())
                .sameSite(cfg.getSameSite())
                .path(COOKIE_PATH)
                .maxAge(Duration.ZERO)
                .build();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    public record IssuedSession(AuthenticatedIdentity identity, String rawToken, ResponseCookie cookie) {}
}
