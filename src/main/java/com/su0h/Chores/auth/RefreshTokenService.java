package com.su0h.Chores.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.su0h.Chores.auth.entities.AdminUser;
import com.su0h.Chores.auth.entities.RefreshToken;
import com.su0h.Chores.auth.repositories.AdminUserRepository;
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
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class RefreshTokenService {
    public static final String COOKIE_PATH = "/api/v1.0/auth";
    private static final long MAX_GRACE_ENTRIES = 1_000;
    private static final int MAX_OIDC_GROUPS_LENGTH = 2_000;
    private static final Logger logger = LoggerFactory.getLogger(RefreshTokenService.class);

    private final RefreshTokenRepository refreshTokenRepository;
    private final AdminUserRepository adminUserRepository;
    private final PocketIdOidcService pocketIdOidcService;
    private final AuthProperties authProperties;
    private final Cache<String, GraceRotationEntry> graceCache;

    public RefreshTokenService(
            RefreshTokenRepository refreshTokenRepository,
            AdminUserRepository adminUserRepository,
            PocketIdOidcService pocketIdOidcService,
            AuthProperties authProperties
    ) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.adminUserRepository = adminUserRepository;
        this.pocketIdOidcService = pocketIdOidcService;
        this.authProperties = authProperties;
        long graceSeconds = Math.max(1L, authProperties.getJwt().getRefreshGraceSeconds());
        this.graceCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(graceSeconds))
                .maximumSize(MAX_GRACE_ENTRIES)
                .build();
    }

    @Transactional
    public IssuedSession createSession(AuthenticatedIdentity identity, String ipAddress, String userAgent) {
        Instant now = Instant.now();
        Instant familyExpiresAt = now.plus(Duration.ofDays(authProperties.getJwt().getMaxSessionDays()));
        Instant candidateExpiresAt = now.plus(Duration.ofDays(authProperties.getJwt().getRefreshTtlDays()));
        Instant expiresAt = candidateExpiresAt.isAfter(familyExpiresAt) ? familyExpiresAt : candidateExpiresAt;

        String familyId = UUID.randomUUID().toString();
        String rawToken = TokenHashUtil.generateRandomToken(32);
        String tokenHash = TokenHashUtil.sha256Hex(rawToken);

        RefreshToken entity = new RefreshToken(
                tokenHash,
                familyId,
                identity.subject(),
                identity.username(),
                identity.authMethod(),
                expiresAt,
                familyExpiresAt,
                now,
                truncate(ipAddress, 64),
                truncate(userAgent, 255),
                truncate(identity.verifiedEmail(), 255),
                serializeGroups(identity.groups())
        );
        refreshTokenRepository.save(entity);
        return new IssuedSession(identity, rawToken, buildRefreshCookie(rawToken, clampPositive(Duration.between(now, expiresAt))));
    }

    @Transactional(noRollbackFor = UnauthorizedException.class)
    public IssuedSession rotateSession(String rawToken, String ipAddress, String userAgent) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new UnauthorizedException("Missing refresh token");
        }

        String tokenHash = TokenHashUtil.sha256Hex(rawToken);
        RefreshToken existing = refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(() -> new UnauthorizedException("Invalid refresh token"));

        Instant now = Instant.now();

        if (existing.getRevokedAt() != null || existing.getReplacedByHash() != null) {
            long graceSeconds = authProperties.getJwt().getRefreshGraceSeconds();
            if (graceSeconds > 0
                    && existing.getReplacedByHash() != null
                    && existing.getRevokedAt() != null
                    && !existing.getRevokedAt().plusSeconds(graceSeconds).isBefore(now)) {
                GraceRotationEntry cached = graceCache.getIfPresent(tokenHash);
                if (cached != null && TokenHashUtil.constantTimeEquals(
                        TokenHashUtil.sha256Hex(cached.rawToken()), existing.getReplacedByHash())) {
                    RefreshToken replacement = refreshTokenRepository.findByTokenHash(existing.getReplacedByHash())
                            .orElse(null);
                    Instant replacementFamilyCap = replacement != null && replacement.getFamilyExpiresAt() != null
                            ? replacement.getFamilyExpiresAt()
                            : (replacement != null ? replacement.getExpiresAt() : null);
                    if (replacement != null
                            && replacement.getRevokedAt() == null
                            && replacement.getExpiresAt().isAfter(now)
                            && replacementFamilyCap.isAfter(now)) {
                        AuthenticatedIdentity verifiedIdentity = verifyEligibility(replacement, now);
                        return new IssuedSession(
                                verifiedIdentity,
                                cached.rawToken(),
                                buildRefreshCookie(cached.rawToken(), clampPositive(Duration.between(now, replacement.getExpiresAt())))
                        );
                    }
                }
            }

            logger.warn("Refresh token reuse detected for family '{}' (subject='{}'); revoking entire family.",
                    existing.getFamilyId(), existing.getSubject());
            revokeFamilyInternal(existing.getFamilyId(), now);
            throw new UnauthorizedException("Session invalidated due to token reuse");
        }

        Instant familyExpiresAt = existing.getFamilyExpiresAt() != null
                ? existing.getFamilyExpiresAt()
                : existing.getExpiresAt();
        if (!existing.getExpiresAt().isAfter(now) || !familyExpiresAt.isAfter(now)) {
            existing.setRevokedAt(now);
            refreshTokenRepository.save(existing);
            evictGraceByFamily(existing.getFamilyId());
            throw new UnauthorizedException("Refresh token expired");
        }

        AuthenticatedIdentity verifiedIdentity = verifyEligibility(existing, now);

        String nextRawToken = TokenHashUtil.generateRandomToken(32);
        String nextHash = TokenHashUtil.sha256Hex(nextRawToken);
        Instant candidateNextExpiry = now.plus(Duration.ofDays(authProperties.getJwt().getRefreshTtlDays()));
        Instant nextExpiresAt = candidateNextExpiry.isAfter(familyExpiresAt) ? familyExpiresAt : candidateNextExpiry;

        existing.setRevokedAt(now);
        existing.setReplacedByHash(nextHash);
        refreshTokenRepository.save(existing);

        RefreshToken next = new RefreshToken(
                nextHash,
                existing.getFamilyId(),
                existing.getSubject(),
                verifiedIdentity.username(),
                existing.getAuthMethod(),
                nextExpiresAt,
                familyExpiresAt,
                now,
                truncate(ipAddress, 64),
                truncate(userAgent, 255),
                existing.getOidcEmail(),
                existing.getOidcGroups()
        );
        refreshTokenRepository.saveAndFlush(next);

        if (authProperties.getJwt().getRefreshGraceSeconds() > 0) {
            graceCache.put(tokenHash, new GraceRotationEntry(existing.getFamilyId(), existing.getSubject(), nextRawToken));
        }

        return new IssuedSession(
                verifiedIdentity,
                nextRawToken,
                buildRefreshCookie(nextRawToken, clampPositive(Duration.between(now, nextExpiresAt)))
        );
    }

    @Transactional
    public void revokeSession(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        String tokenHash = TokenHashUtil.sha256Hex(rawToken);
        refreshTokenRepository.findByTokenHash(tokenHash).ifPresent(token ->
                revokeFamilyInternal(token.getFamilyId(), Instant.now())
        );
    }

    @Transactional
    public void revokeAllForSubject(String subject) {
        refreshTokenRepository.revokeAllForSubject(subject, Instant.now());
        evictGraceBySubject(subject);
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
        return buildRefreshCookie(rawToken, Duration.ofDays(authProperties.getJwt().getRefreshTtlDays()));
    }

    public ResponseCookie buildRefreshCookie(String rawToken, Duration maxAge) {
        AuthProperties.Cookie cfg = authProperties.getCookie();
        return ResponseCookie.from(cfg.getName(), rawToken)
                .httpOnly(true)
                .secure(cfg.isSecure())
                .sameSite(cfg.getSameSite())
                .path(COOKIE_PATH)
                .maxAge(maxAge)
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

    private AuthenticatedIdentity verifyEligibility(RefreshToken token, Instant now) {
        String authMethod = token.getAuthMethod();
        String subject = token.getSubject();

        if ("local".equals(authMethod)) {
            if (!authProperties.getLocal().isEnabled()) {
                logger.warn("Rejecting local refresh for subject '{}' because local login is disabled.", subject);
                revokeFamilyInternal(token.getFamilyId(), now);
                throw new UnauthorizedException("Local admin login is disabled");
            }
            Long userId = parseLocalUserId(subject);
            Optional<AdminUser> maybeUser = userId == null ? Optional.empty() : adminUserRepository.findById(userId);
            if (maybeUser.isEmpty() || !maybeUser.get().isEnabled()) {
                logger.warn("Rejecting refresh for disabled or deleted local admin '{}'; revoking family '{}'.",
                        subject, token.getFamilyId());
                revokeFamilyInternal(token.getFamilyId(), now);
                throw new UnauthorizedException("Admin account is no longer authorized");
            }
            return AuthenticatedIdentity.admin(subject, maybeUser.get().getUsername(), "local");
        }

        if ("pocket-id".equals(authMethod)) {
            if (!pocketIdOidcService.isEnabled()) {
                logger.warn("Rejecting Pocket ID refresh for subject '{}' because Pocket ID is disabled.", subject);
                revokeFamilyInternal(token.getFamilyId(), now);
                throw new UnauthorizedException("Pocket ID login is disabled");
            }
            String rawSub = (subject != null && subject.startsWith("oidc:"))
                    ? subject.substring("oidc:".length())
                    : null;
            List<String> groups = deserializeGroups(token.getOidcGroups());
            if (!pocketIdOidcService.isAuthorizedSnapshot(rawSub, token.getOidcEmail(), groups)) {
                logger.warn("Rejecting Pocket ID refresh for '{}' — no longer permitted by allowlist; revoking family '{}'.",
                        subject, token.getFamilyId());
                revokeFamilyInternal(token.getFamilyId(), now);
                throw new UnauthorizedException("OIDC account is no longer authorized");
            }
            return AuthenticatedIdentity.adminOidc(subject, token.getUsername(), "pocket-id", token.getOidcEmail(), groups);
        }

        logger.warn("Rejecting refresh with unknown auth method '{}' (subject='{}'); revoking family '{}'.",
                authMethod, subject, token.getFamilyId());
        revokeFamilyInternal(token.getFamilyId(), now);
        throw new UnauthorizedException("Session is no longer authorized");
    }

    private void revokeFamilyInternal(String familyId, Instant now) {
        refreshTokenRepository.revokeFamily(familyId, now);
        evictGraceByFamily(familyId);
    }

    private void evictGraceByFamily(String familyId) {
        graceCache.asMap().values().removeIf(entry -> familyId.equals(entry.familyId()));
    }

    private void evictGraceBySubject(String subject) {
        graceCache.asMap().values().removeIf(entry -> subject.equals(entry.subject()));
    }

    private static Long parseLocalUserId(String subject) {
        if (subject == null || !subject.startsWith("local:")) {
            return null;
        }
        try {
            return Long.parseLong(subject.substring("local:".length()));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String serializeGroups(List<String> groups) {
        if (groups == null || groups.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String group : groups) {
            if (group == null) {
                continue;
            }
            String trimmed = group.trim();
            if (trimmed.isEmpty() || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
                continue;
            }
            int addedLength = (sb.isEmpty() ? 0 : 1) + trimmed.length();
            if (sb.length() + addedLength > MAX_OIDC_GROUPS_LENGTH) {
                break;
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(trimmed);
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static List<String> deserializeGroups(String serialized) {
        if (serialized == null || serialized.isBlank()) {
            return List.of();
        }
        return Arrays.stream(serialized.split("\n"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static Duration clampPositive(Duration duration) {
        return (duration.isNegative() || duration.isZero()) ? Duration.ofSeconds(1) : duration;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private record GraceRotationEntry(String familyId, String subject, String rawToken) {}

    public record IssuedSession(AuthenticatedIdentity identity, String rawToken, ResponseCookie cookie) {}
}
