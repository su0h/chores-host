package com.su0h.Chores.auth;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

@Component
@ConfigurationProperties(prefix = "auth")
public class AuthProperties {
    private Jwt jwt = new Jwt();
    private Cookie cookie = new Cookie();
    private Local local = new Local();
    private RateLimit rateLimit = new RateLimit();
    private String frontendUrl = "http://localhost:4200";
    private String corsOrigins = "http://localhost:4200,http://127.0.0.1:4200,https://chores.home.arpa";

    @PostConstruct
    void validate() {
        String secret = jwt.getSecret() == null ? "" : jwt.getSecret().trim();
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(
                    "JWT_SECRET must be set and at least 32 UTF-8 bytes long for HS256 signing."
            );
        }
        if (jwt.getAccessTtlMinutes() < 1) {
            throw new IllegalStateException("JWT_ACCESS_TTL_MINUTES must be at least 1.");
        }
        if (jwt.getRefreshTtlDays() < 1) {
            throw new IllegalStateException("JWT_REFRESH_TTL_DAYS must be at least 1.");
        }
        if (jwt.getMaxSessionDays() < 1) {
            throw new IllegalStateException("JWT_MAX_SESSION_DAYS must be at least 1.");
        }
        if (jwt.getRefreshGraceSeconds() < 0) {
            throw new IllegalStateException("JWT_REFRESH_GRACE_SECONDS cannot be negative.");
        }

        List<String> origins = getAllowedOrigins();
        if (origins.isEmpty()) {
            throw new IllegalStateException("CORS_ORIGINS must specify at least one explicit origin.");
        }
        for (String origin : origins) {
            if ("*".equals(origin) || origin.contains("*")) {
                throw new IllegalStateException(
                        "CORS_ORIGINS cannot contain wildcards ('*') when credentials/cookies are enabled."
                );
            }
            validateHttpUri(origin, "CORS origin");
        }

        String normalizedFrontend = stripTrailingSlash(frontendUrl);
        validateHttpUri(normalizedFrontend, "FRONTEND_URL");
        String frontendOrigin = extractOrigin(normalizedFrontend);
        if (!origins.contains(frontendOrigin)) {
            throw new IllegalStateException(
                    "FRONTEND_URL origin (" + frontendOrigin + ") must be listed in CORS_ORIGINS."
            );
        }
    }

    public List<String> getAllowedOrigins() {
        return splitCsv(corsOrigins).stream()
                .map(AuthProperties::stripTrailingSlash)
                .distinct()
                .toList();
    }

    public String getNormalizedFrontendUrl() {
        return stripTrailingSlash(frontendUrl);
    }

    public static String stripTrailingSlash(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    public static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    public static boolean isNotBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }

    public static String extractOrigin(String url) {
        URI uri = URI.create(url);
        int port = uri.getPort();
        if (port == -1) {
            return uri.getScheme() + "://" + uri.getHost();
        }
        return uri.getScheme() + "://" + uri.getHost() + ":" + port;
    }

    private static void validateHttpUri(String raw, String label) {
        try {
            URI uri = URI.create(raw);
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) || uri.getHost() == null) {
                throw new IllegalStateException(label + " must be a valid http:// or https:// URL: " + raw);
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(label + " is not a valid URL: " + raw, ex);
        }
    }

    public Jwt getJwt() { return jwt; }
    public void setJwt(Jwt jwt) { this.jwt = jwt; }
    public Cookie getCookie() { return cookie; }
    public void setCookie(Cookie cookie) { this.cookie = cookie; }
    public Local getLocal() { return local; }
    public void setLocal(Local local) { this.local = local; }
    public RateLimit getRateLimit() { return rateLimit; }
    public void setRateLimit(RateLimit rateLimit) { this.rateLimit = rateLimit; }
    public String getFrontendUrl() { return frontendUrl; }
    public void setFrontendUrl(String frontendUrl) { this.frontendUrl = frontendUrl; }
    public String getCorsOrigins() { return corsOrigins; }
    public void setCorsOrigins(String corsOrigins) { this.corsOrigins = corsOrigins; }

    public static class Jwt {
        private String secret = "";
        private String issuer = "chores-host";
        private String audience = "chores-admin";
        private long accessTtlMinutes = 15;
        private long refreshTtlDays = 7;
        private long maxSessionDays = 30;
        private long refreshGraceSeconds = 10;

        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        public String getIssuer() { return issuer; }
        public void setIssuer(String issuer) { this.issuer = issuer; }
        public String getAudience() { return audience; }
        public void setAudience(String audience) { this.audience = audience; }
        public long getAccessTtlMinutes() { return accessTtlMinutes; }
        public void setAccessTtlMinutes(long accessTtlMinutes) { this.accessTtlMinutes = accessTtlMinutes; }
        public long getRefreshTtlDays() { return refreshTtlDays; }
        public void setRefreshTtlDays(long refreshTtlDays) { this.refreshTtlDays = refreshTtlDays; }
        public long getMaxSessionDays() { return maxSessionDays; }
        public void setMaxSessionDays(long maxSessionDays) { this.maxSessionDays = maxSessionDays; }
        public long getRefreshGraceSeconds() { return refreshGraceSeconds; }
        public void setRefreshGraceSeconds(long refreshGraceSeconds) { this.refreshGraceSeconds = refreshGraceSeconds; }
    }

    public static class Cookie {
        private String name = "chores_refresh_token";
        private boolean secure = true;
        private String sameSite = "Lax";

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public boolean isSecure() { return secure; }
        public void setSecure(boolean secure) { this.secure = secure; }
        public String getSameSite() { return sameSite; }
        public void setSameSite(String sameSite) { this.sameSite = sameSite; }
    }

    public static class Local {
        private boolean enabled = true;
        private String bootstrapUsername = "";
        private String bootstrapPassword = "";
        private String bootstrapPasswordHash = "";
        private int maxFailedAttempts = 5;
        private long lockoutMinutes = 15;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getBootstrapUsername() { return bootstrapUsername; }
        public void setBootstrapUsername(String bootstrapUsername) { this.bootstrapUsername = bootstrapUsername; }
        public String getBootstrapPassword() { return bootstrapPassword; }
        public void setBootstrapPassword(String bootstrapPassword) { this.bootstrapPassword = bootstrapPassword; }
        public String getBootstrapPasswordHash() { return bootstrapPasswordHash; }
        public void setBootstrapPasswordHash(String bootstrapPasswordHash) { this.bootstrapPasswordHash = bootstrapPasswordHash; }
        public int getMaxFailedAttempts() { return maxFailedAttempts; }
        public void setMaxFailedAttempts(int maxFailedAttempts) { this.maxFailedAttempts = maxFailedAttempts; }
        public long getLockoutMinutes() { return lockoutMinutes; }
        public void setLockoutMinutes(long lockoutMinutes) { this.lockoutMinutes = lockoutMinutes; }
    }

    public static class RateLimit {
        private int maxAttempts = 10;
        private long windowSeconds = 300;

        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int maxAttempts) { this.maxAttempts = maxAttempts; }
        public long getWindowSeconds() { return windowSeconds; }
        public void setWindowSeconds(long windowSeconds) { this.windowSeconds = windowSeconds; }
    }
}
