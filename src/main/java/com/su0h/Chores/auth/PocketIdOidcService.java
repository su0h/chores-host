package com.su0h.Chores.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.su0h.Chores.exceptions.ForbiddenException;
import com.su0h.Chores.exceptions.UnauthorizedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
public class PocketIdOidcService {
    public static final String BINDING_COOKIE_NAME = "chores_oidc_binding";
    public static final String CALLBACK_PATH = "/api/v1.0/auth/oidc/pocket-id/callback";
    private static final Duration STATE_TTL = Duration.ofMinutes(5);
    private static final long MAX_PENDING_STATES = 1_000;
    private static final Logger logger = LoggerFactory.getLogger(PocketIdOidcService.class);

    private final AuthProperties authProperties;
    private final RestClient restClient;
    private final Cache<String, PendingOidcState> pendingStates = Caffeine.newBuilder()
            .expireAfterWrite(STATE_TTL)
            .maximumSize(MAX_PENDING_STATES)
            .build();

    private volatile DiscoveryDocument cachedDiscovery;
    private volatile NimbusJwtDecoder cachedDecoder;
    private volatile String cachedIssuerUri;

    public PocketIdOidcService(AuthProperties authProperties, RestClient oidcRestClient) {
        this.authProperties = authProperties;
        this.restClient = oidcRestClient;
    }

    public boolean isEnabled() {
        return authProperties.isPocketIdEnabled();
    }

    public OidcLoginStart startLogin() {
        if (!isEnabled()) {
            throw new ForbiddenException("Pocket ID OIDC login is not configured");
        }

        AuthProperties.PocketId cfg = authProperties.getOidc().getPocketId();
        DiscoveryDocument discovery = loadDiscovery();

        String state = TokenHashUtil.generateRandomToken(32);
        String nonce = TokenHashUtil.generateRandomToken(32);
        String codeVerifier = TokenHashUtil.generateRandomToken(48);
        String codeChallenge = TokenHashUtil.sha256Base64Url(codeVerifier);
        String bindingToken = TokenHashUtil.generateRandomToken(32);
        String bindingHash = TokenHashUtil.sha256Hex(bindingToken);

        pendingStates.put(state, new PendingOidcState(nonce, codeVerifier, bindingHash, Instant.now().plus(STATE_TTL)));

        String authorizationUrl = UriComponentsBuilder.fromUriString(discovery.authorizationEndpoint())
                .queryParam("response_type", "code")
                .queryParam("client_id", cfg.getClientId())
                .queryParam("redirect_uri", cfg.getRedirectUri())
                .queryParam("scope", cfg.getScopes())
                .queryParam("state", state)
                .queryParam("nonce", nonce)
                .queryParam("code_challenge", codeChallenge)
                .queryParam("code_challenge_method", "S256")
                .build()
                .encode(StandardCharsets.UTF_8)
                .toUriString();

        ResponseCookie bindingCookie = ResponseCookie.from(BINDING_COOKIE_NAME, bindingToken)
                .httpOnly(true)
                .secure(authProperties.getCookie().isSecure())
                .sameSite("Lax")
                .path(CALLBACK_PATH)
                .maxAge(STATE_TTL)
                .build();

        return new OidcLoginStart(authorizationUrl, bindingCookie);
    }

    public AuthenticatedIdentity completeCallback(String code, String state, String bindingToken) {
        if (!isEnabled()) {
            throw new ForbiddenException("Pocket ID OIDC login is not configured");
        }
        if (code == null || code.isBlank() || state == null || state.isBlank() || bindingToken == null || bindingToken.isBlank()) {
            throw new UnauthorizedException("Invalid OIDC callback parameters");
        }

        // Atomically consume state so authorization codes/states cannot be replayed.
        PendingOidcState pending = pendingStates.asMap().remove(state);
        if (pending == null || pending.expiresAt().isBefore(Instant.now())) {
            throw new UnauthorizedException("OIDC login state is missing or expired");
        }

        String presentedBindingHash = TokenHashUtil.sha256Hex(bindingToken);
        if (!TokenHashUtil.constantTimeEquals(presentedBindingHash, pending.bindingHash())) {
            throw new UnauthorizedException("OIDC browser binding verification failed");
        }

        AuthProperties.PocketId cfg = authProperties.getOidc().getPocketId();
        DiscoveryDocument discovery = loadDiscovery();
        TokenResponse tokenResponse = exchangeCode(discovery, cfg, code, pending.codeVerifier());

        if (tokenResponse == null || tokenResponse.idToken() == null || tokenResponse.idToken().isBlank()) {
            throw new UnauthorizedException("OIDC provider did not return an ID token");
        }

        Jwt idToken = decodeAndValidateIdToken(discovery, cfg, tokenResponse.idToken(), pending.nonce());

        String subject = idToken.getSubject();
        if (subject == null || subject.isBlank()) {
            throw new UnauthorizedException("OIDC ID token is missing subject claim");
        }

        Map<String, Object> mergedClaims = new HashMap<>(idToken.getClaims());
        boolean needsUserInfo = (extractVerifiedEmail(mergedClaims) == null || extractGroups(mergedClaims).isEmpty())
                && AuthProperties.isNotBlank(discovery.userinfoEndpoint())
                && AuthProperties.isNotBlank(tokenResponse.accessToken());

        if (needsUserInfo) {
            try {
                Map<String, Object> userInfo = fetchUserInfo(discovery.userinfoEndpoint(), tokenResponse.accessToken());
                if (userInfo != null) {
                    String userInfoSub = asString(userInfo.get("sub"));
                    if (userInfoSub != null && !userInfoSub.equals(subject)) {
                        throw new UnauthorizedException("OIDC userinfo subject mismatch");
                    }
                    userInfo.forEach(mergedClaims::putIfAbsent);
                    if (extractGroups(mergedClaims).isEmpty() && userInfo.containsKey("groups")) {
                        mergedClaims.put("groups", userInfo.get("groups"));
                    }
                }
            } catch (UnauthorizedException ex) {
                throw ex;
            } catch (Exception ex) {
                logger.warn("Unable to fetch Pocket ID userinfo claims: {}", ex.getMessage());
            }
        }

        String verifiedEmail = extractVerifiedEmail(mergedClaims);
        List<String> groups = extractGroups(mergedClaims);

        if (!isAuthorized(cfg, subject, verifiedEmail, groups)) {
            logger.warn("Rejected Pocket ID user '{}' (sub='{}') — not permitted by allowlist policy.",
                    resolveDisplayUsername(mergedClaims, subject), subject);
            throw new ForbiddenException("User is not authorized for Chores Admin");
        }

        String displayUsername = resolveDisplayUsername(mergedClaims, subject);
        return AuthenticatedIdentity.adminOidc("oidc:" + subject, displayUsername, "pocket-id", verifiedEmail, groups);
    }

    public ResponseCookie buildClearBindingCookie() {
        return ResponseCookie.from(BINDING_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(authProperties.getCookie().isSecure())
                .sameSite("Lax")
                .path(CALLBACK_PATH)
                .maxAge(Duration.ZERO)
                .build();
    }

    private DiscoveryDocument loadDiscovery() {
        String issuerUri = AuthProperties.stripTrailingSlash(authProperties.getOidc().getPocketId().getIssuerUri());
        DiscoveryDocument existing = cachedDiscovery;
        if (existing != null && issuerUri.equals(cachedIssuerUri)) {
            return existing;
        }
        synchronized (this) {
            if (cachedDiscovery != null && issuerUri.equals(cachedIssuerUri)) {
                return cachedDiscovery;
            }
            String discoveryUrl = issuerUri + "/.well-known/openid-configuration";
            DiscoveryDocument fetched = restClient.get()
                    .uri(discoveryUrl)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(DiscoveryDocument.class);
            if (fetched == null
                    || !AuthProperties.isNotBlank(fetched.issuer())
                    || !AuthProperties.isNotBlank(fetched.authorizationEndpoint())
                    || !AuthProperties.isNotBlank(fetched.tokenEndpoint())
                    || !AuthProperties.isNotBlank(fetched.jwksUri())) {
                throw new UnauthorizedException("Pocket ID discovery metadata is incomplete");
            }
            cachedDiscovery = fetched;
            cachedIssuerUri = issuerUri;
            cachedDecoder = null;
            return fetched;
        }
    }

    private TokenResponse exchangeCode(
            DiscoveryDocument discovery,
            AuthProperties.PocketId cfg,
            String code,
            String codeVerifier
    ) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", cfg.getRedirectUri());
        form.add("code_verifier", codeVerifier);

        RestClient.RequestBodySpec requestSpec = restClient.post()
                .uri(discovery.tokenEndpoint())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON);

        if (AuthProperties.isNotBlank(cfg.getClientSecret())) {
            String credentials = cfg.getClientId() + ":" + cfg.getClientSecret();
            String encoded = Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
            requestSpec.header(HttpHeaders.AUTHORIZATION, "Basic " + encoded);
        } else {
            form.add("client_id", cfg.getClientId());
        }

        try {
            return requestSpec.body(form).retrieve().body(TokenResponse.class);
        } catch (Exception ex) {
            logger.warn("Pocket ID token exchange failed: {}", ex.getMessage());
            throw new UnauthorizedException("Failed to exchange OIDC authorization code");
        }
    }

    private Jwt decodeAndValidateIdToken(
            DiscoveryDocument discovery,
            AuthProperties.PocketId cfg,
            String rawIdToken,
            String expectedNonce
    ) {
        NimbusJwtDecoder decoder = getOrCreateDecoder(discovery, cfg);
        Jwt jwt;
        try {
            jwt = decoder.decode(rawIdToken);
        } catch (JwtException ex) {
            logger.warn("Pocket ID ID token validation failed: {}", ex.getMessage());
            throw new UnauthorizedException("OIDC ID token verification failed");
        }

        String tokenNonce = jwt.getClaimAsString("nonce");
        if (!TokenHashUtil.constantTimeEquals(tokenNonce, expectedNonce)) {
            throw new UnauthorizedException("OIDC nonce verification failed");
        }
        return jwt;
    }

    private NimbusJwtDecoder getOrCreateDecoder(DiscoveryDocument discovery, AuthProperties.PocketId cfg) {
        NimbusJwtDecoder existing = cachedDecoder;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedDecoder != null) {
                return cachedDecoder;
            }
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(discovery.jwksUri()).build();
            OAuth2TokenValidator<Jwt> timestampValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
            OAuth2TokenValidator<Jwt> issuerValidator = new JwtIssuerValidator(discovery.issuer());
            OAuth2TokenValidator<Jwt> audienceValidator = token -> {
                List<String> aud = token.getAudience();
                if (aud != null && aud.contains(cfg.getClientId())) {
                    return OAuth2TokenValidatorResult.success();
                }
                return OAuth2TokenValidatorResult.failure(
                        new OAuth2Error("invalid_token", "OIDC ID token audience mismatch", null)
                );
            };
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                    timestampValidator,
                    issuerValidator,
                    audienceValidator
            ));
            cachedDecoder = decoder;
            return decoder;
        }
    }

    private Map<String, Object> fetchUserInfo(String userinfoEndpoint, String accessToken) {
        return restClient.get()
                .uri(userinfoEndpoint)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public boolean isAuthorizedSnapshot(String subject, String verifiedEmail, Collection<String> groups) {
        if (!isEnabled() || subject == null || subject.isBlank()) {
            return false;
        }
        return isAuthorized(authProperties.getOidc().getPocketId(), subject, verifiedEmail, groups);
    }

    private boolean isAuthorized(
            AuthProperties.PocketId cfg,
            String subject,
            String verifiedEmail,
            Collection<String> groups
    ) {
        Set<String> allowedGroups = cfg.getAllowedGroupSet();
        Set<String> allowedEmails = cfg.getAllowedEmailSet();
        Set<String> allowedSubjects = cfg.getAllowedSubjectSet();

        boolean hasAllowList = !allowedGroups.isEmpty() || !allowedEmails.isEmpty() || !allowedSubjects.isEmpty();
        if (!hasAllowList) {
            return cfg.isAllowAllClientUsers();
        }

        if (!allowedSubjects.isEmpty() && allowedSubjects.contains(subject)) {
            return true;
        }

        if (!allowedEmails.isEmpty() && verifiedEmail != null) {
            if (allowedEmails.contains(verifiedEmail.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }

        if (!allowedGroups.isEmpty() && groups != null) {
            for (String group : groups) {
                if (group != null && allowedGroups.contains(group.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }

        return false;
    }

    private static String extractVerifiedEmail(Map<String, Object> claims) {
        if (!Boolean.TRUE.equals(claims.get("email_verified"))) {
            return null;
        }
        return asString(claims.get("email"));
    }

    private static List<String> extractGroups(Map<String, Object> claims) {
        Object raw = claims.get("groups");
        if (raw instanceof Collection<?> col) {
            List<String> groups = new ArrayList<>(col.size());
            for (Object item : col) {
                String value = asString(item);
                if (value != null) {
                    groups.add(value);
                }
            }
            return groups;
        }
        if (raw instanceof String str && !str.isBlank()) {
            return List.of(str);
        }
        return List.of();
    }

    private static String resolveDisplayUsername(Map<String, Object> claims, String fallbackSub) {
        for (String key : List.of("preferred_username", "email", "name")) {
            String value = asString(claims.get(key));
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return fallbackSub;
    }

    private static String asString(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    public record OidcLoginStart(String authorizationUrl, ResponseCookie bindingCookie) {}

    private record PendingOidcState(String nonce, String codeVerifier, String bindingHash, Instant expiresAt) {}

    public record DiscoveryDocument(
            @JsonProperty("issuer") String issuer,
            @JsonProperty("authorization_endpoint") String authorizationEndpoint,
            @JsonProperty("token_endpoint") String tokenEndpoint,
            @JsonProperty("userinfo_endpoint") String userinfoEndpoint,
            @JsonProperty("jwks_uri") String jwksUri
    ) {}

    public record TokenResponse(
            @JsonProperty("access_token") String accessToken,
            @JsonProperty("id_token") String idToken,
            @JsonProperty("token_type") String tokenType
    ) {}
}
