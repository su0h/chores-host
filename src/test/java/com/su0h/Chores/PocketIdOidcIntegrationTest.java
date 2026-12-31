package com.su0h.Chores;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.su0h.Chores.auth.AuthProperties;
import com.su0h.Chores.auth.PocketIdOidcService;
import com.su0h.Chores.auth.TokenHashUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class PocketIdOidcIntegrationTest {
    private static final String CLIENT_ID = "chores-pocket-client";
    private static final String CLIENT_SECRET = "chores-pocket-secret";
    private static final String REDIRECT_URI = "http://localhost:8080/api/v1.0/auth/oidc/pocket-id/callback";

    private static HttpServer mockIdp;
    private static String issuerUri;
    private static RSAKey signingKey;
    private static final AtomicReference<Map<String, Object>> nextTokenConfig = new AtomicReference<>(Map.of());
    private static final AtomicReference<String> lastCodeChallenge = new AtomicReference<>();
    private static final AtomicReference<String> lastNonce = new AtomicReference<>();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthProperties authProperties;

    @DynamicPropertySource
    static void configurePocketId(DynamicPropertyRegistry registry) throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("test-pocket-key").generate();
        mockIdp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockIdp.getAddress().getPort();
        issuerUri = "http://127.0.0.1:" + port;

        mockIdp.createContext("/.well-known/openid-configuration", exchange -> {
            String json = """
                    {
                      "issuer": "%s",
                      "authorization_endpoint": "%s/authorize",
                      "token_endpoint": "%s/api/oidc/token",
                      "userinfo_endpoint": "%s/api/oidc/userinfo",
                      "jwks_uri": "%s/.well-known/jwks.json"
                    }
                    """.formatted(issuerUri, issuerUri, issuerUri, issuerUri, issuerUri);
            writeJson(exchange, 200, json);
        });

        mockIdp.createContext("/.well-known/jwks.json", exchange -> {
            String jwksJson = new JWKSet(signingKey.toPublicJWK()).toString();
            writeJson(exchange, 200, jwksJson);
        });

        mockIdp.createContext("/api/oidc/token", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseForm(body);
            String verifier = params.get("code_verifier");
            String expectedChallenge = lastCodeChallenge.get();
            if (verifier == null || expectedChallenge == null
                    || !expectedChallenge.equals(TokenHashUtil.sha256Base64Url(verifier))) {
                writeJson(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"PKCE mismatch\"}");
                return;
            }

            Map<String, Object> cfg = nextTokenConfig.get();
            String sub = (String) cfg.getOrDefault("sub", "user-123");
            String email = (String) cfg.getOrDefault("email", "alice@home.arpa");
            String username = (String) cfg.getOrDefault("preferred_username", "alice");
            String nonce = (String) cfg.getOrDefault("nonce", lastNonce.get());
            boolean omitEmailVerified = Boolean.TRUE.equals(cfg.get("omit_email_verified"));
            Object emailVerified = cfg.getOrDefault("email_verified", Boolean.TRUE);
            @SuppressWarnings("unchecked")
            List<String> groups = (List<String>) cfg.getOrDefault("groups", List.of("chores-admins"));

            try {
                JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                        .issuer(issuerUri)
                        .audience(CLIENT_ID)
                        .subject(sub)
                        .issueTime(Date.from(Instant.now()))
                        .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                        .claim("nonce", nonce)
                        .claim("email", email)
                        .claim("preferred_username", username)
                        .claim("groups", groups);
                if (!omitEmailVerified) {
                    builder.claim("email_verified", emailVerified);
                }
                JWTClaimsSet claims = builder.build();

                SignedJWT signedJwt = new SignedJWT(
                        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                        claims
                );
                signedJwt.sign(new RSASSASigner(signingKey));

                String json = """
                        {
                          "access_token": "mock-oidc-access-token",
                          "id_token": "%s",
                          "token_type": "Bearer"
                        }
                        """.formatted(signedJwt.serialize());
                writeJson(exchange, 200, json);
            } catch (Exception ex) {
                writeJson(exchange, 500, "{\"error\":\"server_error\"}");
            }
        });

        mockIdp.createContext("/api/oidc/userinfo", exchange -> {
            Map<String, Object> cfg = nextTokenConfig.get();
            String sub = (String) cfg.getOrDefault("sub", "user-123");
            writeJson(exchange, 200, "{\"sub\":\"" + sub + "\"}");
        });

        mockIdp.start();

        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:oidcdb;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;NON_KEYWORDS=VALUE,KEY");
        registry.add("auth.oidc.pocket-id.issuer-uri", () -> issuerUri);
        registry.add("auth.oidc.pocket-id.client-id", () -> CLIENT_ID);
        registry.add("auth.oidc.pocket-id.client-secret", () -> CLIENT_SECRET);
        registry.add("auth.oidc.pocket-id.redirect-uri", () -> REDIRECT_URI);
        registry.add("auth.oidc.pocket-id.allowed-groups", () -> "chores-admins");
    }

    @AfterAll
    static void stopMockIdp() {
        if (mockIdp != null) {
            mockIdp.stop(0);
        }
    }

    @Test
    void pocketIdFlow_authorizedGroup_setsRefreshCookieAndRedirectsCleanly() throws Exception {
        mockMvc.perform(get("/api/v1.0/auth/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pocketIdEnabled").value(true));

        MvcResult startResult = startLoginAndCaptureParams();
        String state = queryParam(startResult.getResponse().getRedirectedUrl(), "state");
        String bindingCookie = AuthIntegrationTest.extractCookieValue(startResult, PocketIdOidcService.BINDING_COOKIE_NAME);
        assertNotNull(bindingCookie);

        nextTokenConfig.set(Map.of(
                "sub", "pocket-alice",
                "preferred_username", "alice",
                "email", "alice@home.arpa",
                "groups", List.of("chores-admins"),
                "nonce", lastNonce.get()
        ));

        MvcResult callbackResult = mockMvc.perform(get(PocketIdOidcService.CALLBACK_PATH)
                        .param("code", "valid-auth-code")
                        .param("state", state)
                        .cookie(new Cookie(PocketIdOidcService.BINDING_COOKIE_NAME, bindingCookie)))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("http://localhost:4200/auth/callback"))
                .andReturn();

        // Ensure no tokens leaked into redirect URL
        String redirectUrl = callbackResult.getResponse().getRedirectedUrl();
        assertNotNull(redirectUrl);
        assertFalse(redirectUrl.contains("token"));
        assertFalse(redirectUrl.contains("code"));

        String refreshRaw = AuthIntegrationTest.extractCookieValue(callbackResult, "chores_refresh_token");
        assertNotNull(refreshRaw);

        // Silent refresh exchanges cookie for an in-memory JWT identifying pocket-id user
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header("X-Requested-With", "chores-web")
                        .header(HttpHeaders.ORIGIN, "http://localhost:4200")
                        .cookie(new Cookie("chores_refresh_token", refreshRaw)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.user.username").value("alice"))
                .andExpect(jsonPath("$.user.authMethod").value("pocket-id"));
    }

    @Test
    void pocketIdFlow_removedFromAllowlist_refreshRevokesSession() throws Exception {
        AuthProperties.PocketId cfg = authProperties.getOidc().getPocketId();
        String originalGroups = cfg.getAllowedGroups();
        try {
            MvcResult startResult = startLoginAndCaptureParams();
            String state = queryParam(startResult.getResponse().getRedirectedUrl(), "state");
            String bindingCookie = AuthIntegrationTest.extractCookieValue(startResult, PocketIdOidcService.BINDING_COOKIE_NAME);

            nextTokenConfig.set(Map.of(
                    "sub", "pocket-bob",
                    "preferred_username", "bob",
                    "email", "bob@home.arpa",
                    "groups", List.of("chores-admins"),
                    "nonce", lastNonce.get()
            ));

            MvcResult callbackResult = mockMvc.perform(get(PocketIdOidcService.CALLBACK_PATH)
                            .param("code", "valid-auth-code")
                            .param("state", state)
                            .cookie(new Cookie(PocketIdOidcService.BINDING_COOKIE_NAME, bindingCookie)))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("http://localhost:4200/auth/callback"))
                    .andReturn();
            String firstRefresh = AuthIntegrationTest.extractCookieValue(callbackResult, "chores_refresh_token");

            MvcResult refreshOk = mockMvc.perform(post("/api/v1.0/auth/refresh")
                            .header("X-Requested-With", "chores-web")
                            .header(HttpHeaders.ORIGIN, "http://localhost:4200")
                            .cookie(new Cookie("chores_refresh_token", firstRefresh)))
                    .andExpect(status().isOk())
                    .andReturn();
            String secondRefresh = AuthIntegrationTest.extractCookieValue(refreshOk, "chores_refresh_token");

            // Remove user's group from allowlist
            cfg.setAllowedGroups("other-admins");

            mockMvc.perform(post("/api/v1.0/auth/refresh")
                            .header("X-Requested-With", "chores-web")
                            .header(HttpHeaders.ORIGIN, "http://localhost:4200")
                            .cookie(new Cookie("chores_refresh_token", secondRefresh)))
                    .andExpect(status().isUnauthorized());

            // Family stays revoked even if group is later re-added
            cfg.setAllowedGroups(originalGroups);
            mockMvc.perform(post("/api/v1.0/auth/refresh")
                            .header("X-Requested-With", "chores-web")
                            .header(HttpHeaders.ORIGIN, "http://localhost:4200")
                            .cookie(new Cookie("chores_refresh_token", secondRefresh)))
                    .andExpect(status().isUnauthorized());
        } finally {
            cfg.setAllowedGroups(originalGroups);
        }
    }

    @Test
    void pocketIdFlow_emailAllowlist_requiresEmailVerifiedTrue() throws Exception {
        AuthProperties.PocketId cfg = authProperties.getOidc().getPocketId();
        String originalGroups = cfg.getAllowedGroups();
        String originalEmails = cfg.getAllowedEmails();
        try {
            cfg.setAllowedGroups("");
            cfg.setAllowedEmails("verified@home.arpa");

            // Absent email_verified -> rejected
            MvcResult start1 = startLoginAndCaptureParams();
            nextTokenConfig.set(Map.of(
                    "sub", "pocket-unattested",
                    "preferred_username", "unattested",
                    "email", "verified@home.arpa",
                    "omit_email_verified", true,
                    "groups", List.of(),
                    "nonce", lastNonce.get()
            ));
            MvcResult cb1 = mockMvc.perform(get(PocketIdOidcService.CALLBACK_PATH)
                            .param("code", "valid-auth-code")
                            .param("state", queryParam(start1.getResponse().getRedirectedUrl(), "state"))
                            .cookie(new Cookie(PocketIdOidcService.BINDING_COOKIE_NAME,
                                    AuthIntegrationTest.extractCookieValue(start1, PocketIdOidcService.BINDING_COOKIE_NAME))))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("http://localhost:4200/login?error=oidc_unauthorized"))
                    .andReturn();
            assertNull(AuthIntegrationTest.extractCookieValue(cb1, "chores_refresh_token"));

            // email_verified=false -> rejected
            MvcResult start2 = startLoginAndCaptureParams();
            nextTokenConfig.set(Map.of(
                    "sub", "pocket-unverified",
                    "preferred_username", "unverified",
                    "email", "verified@home.arpa",
                    "email_verified", false,
                    "groups", List.of(),
                    "nonce", lastNonce.get()
            ));
            MvcResult cb2 = mockMvc.perform(get(PocketIdOidcService.CALLBACK_PATH)
                            .param("code", "valid-auth-code")
                            .param("state", queryParam(start2.getResponse().getRedirectedUrl(), "state"))
                            .cookie(new Cookie(PocketIdOidcService.BINDING_COOKIE_NAME,
                                    AuthIntegrationTest.extractCookieValue(start2, PocketIdOidcService.BINDING_COOKIE_NAME))))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("http://localhost:4200/login?error=oidc_unauthorized"))
                    .andReturn();
            assertNull(AuthIntegrationTest.extractCookieValue(cb2, "chores_refresh_token"));

            // email_verified=true -> allowed and refreshes cleanly
            MvcResult start3 = startLoginAndCaptureParams();
            nextTokenConfig.set(Map.of(
                    "sub", "pocket-verified",
                    "preferred_username", "verified",
                    "email", "verified@home.arpa",
                    "email_verified", true,
                    "groups", List.of(),
                    "nonce", lastNonce.get()
            ));
            MvcResult cb3 = mockMvc.perform(get(PocketIdOidcService.CALLBACK_PATH)
                            .param("code", "valid-auth-code")
                            .param("state", queryParam(start3.getResponse().getRedirectedUrl(), "state"))
                            .cookie(new Cookie(PocketIdOidcService.BINDING_COOKIE_NAME,
                                    AuthIntegrationTest.extractCookieValue(start3, PocketIdOidcService.BINDING_COOKIE_NAME))))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("http://localhost:4200/auth/callback"))
                    .andReturn();
            String refresh1 = AuthIntegrationTest.extractCookieValue(cb3, "chores_refresh_token");
            assertNotNull(refresh1);

            MvcResult refreshOk = mockMvc.perform(post("/api/v1.0/auth/refresh")
                            .header("X-Requested-With", "chores-web")
                            .header(HttpHeaders.ORIGIN, "http://localhost:4200")
                            .cookie(new Cookie("chores_refresh_token", refresh1)))
                    .andExpect(status().isOk())
                    .andReturn();
            String refresh2 = AuthIntegrationTest.extractCookieValue(refreshOk, "chores_refresh_token");

            // Removing email from allowlist revokes refresh
            cfg.setAllowedEmails("someone-else@home.arpa");
            mockMvc.perform(post("/api/v1.0/auth/refresh")
                            .header("X-Requested-With", "chores-web")
                            .header(HttpHeaders.ORIGIN, "http://localhost:4200")
                            .cookie(new Cookie("chores_refresh_token", refresh2)))
                    .andExpect(status().isUnauthorized());
        } finally {
            cfg.setAllowedGroups(originalGroups);
            cfg.setAllowedEmails(originalEmails);
        }
    }

    @Test
    void pocketIdFlow_unauthorizedGroup_redirectsWithoutSessionCookie() throws Exception {
        MvcResult startResult = startLoginAndCaptureParams();
        String state = queryParam(startResult.getResponse().getRedirectedUrl(), "state");
        String bindingCookie = AuthIntegrationTest.extractCookieValue(startResult, PocketIdOidcService.BINDING_COOKIE_NAME);

        nextTokenConfig.set(Map.of(
                "sub", "pocket-eve",
                "preferred_username", "eve",
                "email", "eve@home.arpa",
                "groups", List.of("guests"),
                "nonce", lastNonce.get()
        ));

        MvcResult callbackResult = mockMvc.perform(get(PocketIdOidcService.CALLBACK_PATH)
                        .param("code", "valid-auth-code")
                        .param("state", state)
                        .cookie(new Cookie(PocketIdOidcService.BINDING_COOKIE_NAME, bindingCookie)))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("http://localhost:4200/login?error=oidc_unauthorized"))
                .andReturn();

        assertNull(AuthIntegrationTest.extractCookieValue(callbackResult, "chores_refresh_token"));
    }

    @Test
    void pocketIdFlow_badBindingCookie_rejected() throws Exception {
        MvcResult startResult = startLoginAndCaptureParams();
        String state = queryParam(startResult.getResponse().getRedirectedUrl(), "state");

        MvcResult callbackResult = mockMvc.perform(get(PocketIdOidcService.CALLBACK_PATH)
                        .param("code", "valid-auth-code")
                        .param("state", state)
                        .cookie(new Cookie(PocketIdOidcService.BINDING_COOKIE_NAME, "wrong-binding-token")))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("http://localhost:4200/login?error=oidc_failed"))
                .andReturn();

        assertNull(AuthIntegrationTest.extractCookieValue(callbackResult, "chores_refresh_token"));
    }

    @Test
    void pocketIdFlow_nonceMismatch_rejected() throws Exception {
        MvcResult startResult = startLoginAndCaptureParams();
        String state = queryParam(startResult.getResponse().getRedirectedUrl(), "state");
        String bindingCookie = AuthIntegrationTest.extractCookieValue(startResult, PocketIdOidcService.BINDING_COOKIE_NAME);

        nextTokenConfig.set(Map.of(
                "sub", "pocket-alice",
                "preferred_username", "alice",
                "groups", List.of("chores-admins"),
                "nonce", "tampered-nonce"
        ));

        MvcResult callbackResult = mockMvc.perform(get(PocketIdOidcService.CALLBACK_PATH)
                        .param("code", "valid-auth-code")
                        .param("state", state)
                        .cookie(new Cookie(PocketIdOidcService.BINDING_COOKIE_NAME, bindingCookie)))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("http://localhost:4200/login?error=oidc_failed"))
                .andReturn();

        assertNull(AuthIntegrationTest.extractCookieValue(callbackResult, "chores_refresh_token"));
    }

    private MvcResult startLoginAndCaptureParams() throws Exception {
        MvcResult startResult = mockMvc.perform(get("/api/v1.0/auth/oidc/pocket-id/login"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, startsWith(issuerUri + "/authorize")))
                .andExpect(header().string(HttpHeaders.LOCATION, containsString("code_challenge_method=S256")))
                .andReturn();

        String location = startResult.getResponse().getRedirectedUrl();
        lastCodeChallenge.set(queryParam(location, "code_challenge"));
        lastNonce.set(queryParam(location, "nonce"));
        return startResult;
    }

    private static String queryParam(String url, String key) {
        String value = UriComponentsBuilder.fromUriString(url).build().getQueryParams().getFirst(key);
        return value == null ? null : URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> map = new HashMap<>();
        for (String pair : body.split("&")) {
            if (pair.isBlank()) continue;
            int idx = pair.indexOf('=');
            if (idx > 0) {
                map.put(
                        URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8)
                );
            }
        }
        return map;
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
