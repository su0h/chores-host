package com.su0h.Chores.auth.entities;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(
        name = "refresh_token",
        indexes = {
                @Index(name = "idx_refresh_token_family", columnList = "family_id"),
                @Index(name = "idx_refresh_token_subject", columnList = "subject")
        }
)
public class RefreshToken {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    @Column(name = "family_id", nullable = false, length = 64)
    private String familyId;

    @Column(nullable = false, length = 255)
    private String subject;

    @Column(nullable = false, length = 255)
    private String username;

    @Column(name = "auth_method", nullable = false, length = 32)
    private String authMethod;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "family_expires_at")
    private Instant familyExpiresAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Column(name = "replaced_by_hash", length = 64)
    private String replacedByHash;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "ip_address", length = 64)
    private String ipAddress;

    @Column(name = "user_agent", length = 255)
    private String userAgent;

    @Column(name = "oidc_email", length = 255)
    private String oidcEmail;

    @Column(name = "oidc_groups", length = 2000)
    private String oidcGroups;

    protected RefreshToken() {}

    public RefreshToken(
            String tokenHash,
            String familyId,
            String subject,
            String username,
            String authMethod,
            Instant expiresAt,
            Instant createdAt,
            String ipAddress,
            String userAgent
    ) {
        this(tokenHash, familyId, subject, username, authMethod, expiresAt, null, createdAt, ipAddress, userAgent, null, null);
    }

    public RefreshToken(
            String tokenHash,
            String familyId,
            String subject,
            String username,
            String authMethod,
            Instant expiresAt,
            Instant familyExpiresAt,
            Instant createdAt,
            String ipAddress,
            String userAgent,
            String oidcEmail,
            String oidcGroups
    ) {
        this.tokenHash = tokenHash;
        this.familyId = familyId;
        this.subject = subject;
        this.username = username;
        this.authMethod = authMethod;
        this.expiresAt = expiresAt;
        this.familyExpiresAt = familyExpiresAt;
        this.createdAt = createdAt;
        this.ipAddress = ipAddress;
        this.userAgent = userAgent;
        this.oidcEmail = oidcEmail;
        this.oidcGroups = oidcGroups;
    }

    public Long getId() { return id; }
    public String getTokenHash() { return tokenHash; }
    public String getFamilyId() { return familyId; }
    public String getSubject() { return subject; }
    public String getUsername() { return username; }
    public String getAuthMethod() { return authMethod; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getFamilyExpiresAt() { return familyExpiresAt; }
    public void setFamilyExpiresAt(Instant familyExpiresAt) { this.familyExpiresAt = familyExpiresAt; }
    public Instant getRevokedAt() { return revokedAt; }
    public void setRevokedAt(Instant revokedAt) { this.revokedAt = revokedAt; }
    public String getReplacedByHash() { return replacedByHash; }
    public void setReplacedByHash(String replacedByHash) { this.replacedByHash = replacedByHash; }
    public Instant getCreatedAt() { return createdAt; }
    public String getIpAddress() { return ipAddress; }
    public String getUserAgent() { return userAgent; }
    public String getOidcEmail() { return oidcEmail; }
    public String getOidcGroups() { return oidcGroups; }
}
