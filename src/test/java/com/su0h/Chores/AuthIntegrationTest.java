package com.su0h.Chores;

import com.su0h.Chores.auth.LocalAuthService;
import com.su0h.Chores.auth.LoginRateLimiter;
import com.su0h.Chores.auth.RefreshTokenService;
import com.su0h.Chores.auth.TokenHashUtil;
import com.su0h.Chores.auth.entities.AdminUser;
import com.su0h.Chores.auth.entities.RefreshToken;
import com.su0h.Chores.auth.repositories.AdminUserRepository;
import com.su0h.Chores.auth.repositories.RefreshTokenRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:authdb;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;NON_KEYWORDS=VALUE,KEY",
        "auth.local.max-failed-attempts=3",
        "auth.rate-limit.max-attempts=5",
        "auth.rate-limit.window-seconds=60"
})
class AuthIntegrationTest {
    private static final String ADMIN_USER = "admin";
    private static final String ADMIN_PASS = "TestAdminPassword123!";
    private static final String ORIGIN = "http://localhost:4200";
    private static final String CSRF_HEADER = "X-Requested-With";
    private static final String CSRF_VALUE = "chores-web";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AdminUserRepository adminUserRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private LoginRateLimiter loginRateLimiter;

    @Autowired
    private LocalAuthService localAuthService;

    @Autowired
    private RefreshTokenService refreshTokenService;

    @BeforeEach
    void resetAuthState() {
        loginRateLimiter.resetAll();
        refreshTokenRepository.deleteAll();
        AdminUser admin = adminUserRepository.findByUsernameIgnoreCase(ADMIN_USER)
                .orElseGet(() -> adminUserRepository.save(
                        new AdminUser(ADMIN_USER, passwordEncoder.encode(ADMIN_PASS), Instant.now())
                ));
        admin.setPasswordHash(passwordEncoder.encode(ADMIN_PASS));
        admin.setFailedAttempts(0);
        admin.setLockedUntil(null);
        admin.setEnabled(true);
        adminUserRepository.save(admin);
    }

    @Test
    void publicEndpointsAccessible_protectedEndpointsRequireJwt() throws Exception {
        mockMvc.perform(get("/api/v1.0/task-assignments"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskAssignments").isArray());

        mockMvc.perform(get("/api/v1.0/auth/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.localEnabled").value(true))
                .andExpect(jsonPath("$.pocketIdEnabled").value(false))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));

        mockMvc.perform(post("/api/v1.0/task-assignments/shift"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        mockMvc.perform(post("/api/v1.0/task-assignments/unshift"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1.0/admin/persons"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1.0/admin/persons")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer invalid.tampered.jwt"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1.0/auth/me"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginSetsHttpOnlyCookie_accessesProtectedEndpoints_andRefreshesWithRotation() throws Exception {
        MvcResult loginResult = mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASS + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.user.username").value("admin"))
                .andExpect(jsonPath("$.user.authMethod").value("local"))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/api/v1.0/auth")))
                .andReturn();

        String accessToken = extractJsonField(loginResult.getResponse().getContentAsString(), "accessToken");
        String firstRefreshRaw = extractCookieValue(loginResult, "chores_refresh_token");
        assertNotNull(firstRefreshRaw);

        // Authenticated /auth/me works
        mockMvc.perform(get("/api/v1.0/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("admin"))
                .andExpect(jsonPath("$.roles[0]").value("ROLE_ADMIN"));

        // Refresh requires CSRF header and allowed Origin
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .cookie(new Cookie("chores_refresh_token", firstRefreshRaw)))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, "https://evil.example.com")
                        .cookie(new Cookie("chores_refresh_token", firstRefreshRaw)))
                .andExpect(status().isForbidden());

        // Valid refresh rotates cookie (T1 -> T2)
        MvcResult refreshResult = mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", firstRefreshRaw)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();

        String secondRefreshRaw = extractCookieValue(refreshResult, "chores_refresh_token");
        assertNotNull(secondRefreshRaw);
        assertNotEquals(firstRefreshRaw, secondRefreshRaw);

        // Rotate again (T2 -> T3) so T2 is no longer the active replacement for T1
        MvcResult thirdRefreshResult = mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", secondRefreshRaw)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();

        String thirdRefreshRaw = extractCookieValue(thirdRefreshResult, "chores_refresh_token");
        assertNotNull(thirdRefreshRaw);
        assertNotEquals(secondRefreshRaw, thirdRefreshRaw);

        // Replay of the superseded T1 fails AND revokes the entire family!
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", firstRefreshRaw)))
                .andExpect(status().isUnauthorized());

        // Now even the legitimate T3 must be rejected because its family was revoked!
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", thirdRefreshRaw)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void disabledOrDeletedLocalAdminCannotRefresh() throws Exception {
        // 1. Disabling via LocalAuthService revokes active sessions immediately
        MvcResult login1 = loginAdmin();
        String refresh1 = extractCookieValue(login1, "chores_refresh_token");
        AdminUser admin = adminUserRepository.findByUsernameIgnoreCase(ADMIN_USER).orElseThrow();

        localAuthService.setUserEnabled(admin.getId(), false);

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", refresh1)))
                .andExpect(status().isUnauthorized());

        // Re-enable admin — previously revoked cookie stays revoked
        localAuthService.setUserEnabled(admin.getId(), true);
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", refresh1)))
                .andExpect(status().isUnauthorized());

        // 2. Disabling directly in DB is caught on refresh and revokes the family
        MvcResult login2 = loginAdmin();
        String refresh2 = extractCookieValue(login2, "chores_refresh_token");
        admin = adminUserRepository.findByUsernameIgnoreCase(ADMIN_USER).orElseThrow();
        admin.setEnabled(false);
        adminUserRepository.save(admin);

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", refresh2)))
                .andExpect(status().isUnauthorized());

        admin.setEnabled(true);
        adminUserRepository.save(admin);
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", refresh2)))
                .andExpect(status().isUnauthorized());

        // 3. Deleted AdminUser is rejected on refresh
        AdminUser tempUser = adminUserRepository.save(
                new AdminUser("temp-admin", passwordEncoder.encode(ADMIN_PASS), Instant.now())
        );
        MvcResult tempLogin = mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"temp-admin\",\"password\":\"" + ADMIN_PASS + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String tempRefresh = extractCookieValue(tempLogin, "chores_refresh_token");
        adminUserRepository.delete(tempUser);

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", tempRefresh)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void refreshRejectedAfterAbsoluteFamilyExpiration() throws Exception {
        MvcResult loginResult = loginAdmin();
        String refreshRaw = extractCookieValue(loginResult, "chores_refresh_token");
        assertNotNull(refreshRaw);

        RefreshToken stored = refreshTokenRepository.findByTokenHash(TokenHashUtil.sha256Hex(refreshRaw)).orElseThrow();
        stored.setFamilyExpiresAt(Instant.now().minusSeconds(5));
        refreshTokenRepository.save(stored);

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", refreshRaw)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void concurrentRefreshWithinGraceWindow_returnsSameSessionWithoutRevokingFamily() throws Exception {
        MvcResult loginResult = loginAdmin();
        String firstRefreshRaw = extractCookieValue(loginResult, "chores_refresh_token");
        assertNotNull(firstRefreshRaw);

        RefreshToken initial = refreshTokenRepository.findByTokenHash(TokenHashUtil.sha256Hex(firstRefreshRaw)).orElseThrow();
        String familyId = initial.getFamilyId();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);

            Future<RefreshTokenService.IssuedSession> f1 = executor.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return refreshTokenService.rotateSession(firstRefreshRaw, "127.0.0.1", "tab-1");
            });
            Future<RefreshTokenService.IssuedSession> f2 = executor.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return refreshTokenService.rotateSession(firstRefreshRaw, "127.0.0.1", "tab-2");
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();

            RefreshTokenService.IssuedSession s1 = f1.get(10, TimeUnit.SECONDS);
            RefreshTokenService.IssuedSession s2 = f2.get(10, TimeUnit.SECONDS);
            assertEquals(s1.rawToken(), s2.rawToken());

            List<RefreshToken> familyTokens = refreshTokenRepository.findByFamilyId(familyId);
            long activeCount = familyTokens.stream().filter(t -> t.getRevokedAt() == null).count();
            assertEquals(1, activeCount);

            // Subsequent refresh using the rotated token still succeeds
            mockMvc.perform(post("/api/v1.0/auth/refresh")
                            .header(CSRF_HEADER, CSRF_VALUE)
                            .header(HttpHeaders.ORIGIN, ORIGIN)
                            .cookie(new Cookie("chores_refresh_token", s1.rawToken())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.accessToken").isNotEmpty());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void replayAfterGraceWindowOrAfterLogout_revokesSessionFamily() throws Exception {
        // 1. Backdated rotated token past grace window triggers family revocation
        MvcResult login1 = loginAdmin();
        String firstRefreshRaw = extractCookieValue(login1, "chores_refresh_token");
        MvcResult rotate1 = mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", firstRefreshRaw)))
                .andExpect(status().isOk())
                .andReturn();
        String secondRefreshRaw = extractCookieValue(rotate1, "chores_refresh_token");

        RefreshToken oldToken = refreshTokenRepository.findByTokenHash(TokenHashUtil.sha256Hex(firstRefreshRaw)).orElseThrow();
        oldToken.setRevokedAt(Instant.now().minusSeconds(60));
        refreshTokenRepository.save(oldToken);

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", firstRefreshRaw)))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", secondRefreshRaw)))
                .andExpect(status().isUnauthorized());

        // 2. Logout invalidates grace reuse of previously rotated token immediately
        MvcResult login2 = loginAdmin();
        String t1 = extractCookieValue(login2, "chores_refresh_token");
        MvcResult rotate2 = mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", t1)))
                .andExpect(status().isOk())
                .andReturn();
        String t2 = extractCookieValue(rotate2, "chores_refresh_token");

        mockMvc.perform(post("/api/v1.0/auth/logout")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", t2)))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", t1)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void logoutRevokesSessionFamilyAndClearsCookie() throws Exception {
        MvcResult loginResult = loginAdmin();
        String refreshRaw = extractCookieValue(loginResult, "chores_refresh_token");

        mockMvc.perform(post("/api/v1.0/auth/logout")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", refreshRaw)))
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));

        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", refreshRaw)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void failedLoginsTriggerAccountLockout() throws Exception {
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/api/v1.0/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"admin\",\"password\":\"WrongPassword!\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.message").value("Invalid username or password"));
        }

        // Verify account really is locked server-side
        AdminUser admin = adminUserRepository.findByUsernameIgnoreCase(ADMIN_USER).orElseThrow();
        assertNotNull(admin.getLockedUntil());
        assertTrue(admin.getLockedUntil().isAfter(Instant.now()));

        // Even correct password is now rejected while locked with generic error (no username enumeration)
        mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASS + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid username or password"));
    }

    @Test
    void excessiveLoginAttemptsTriggerRateLimit429() throws Exception {
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/v1.0/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"unknownuser\",\"password\":\"WrongPassword!\"}"))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"unknownuser\",\"password\":\"WrongPassword!\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));
    }

    @Test
    void changePasswordUpdatesHashAndRevokesExistingSessions() throws Exception {
        MvcResult loginResult = loginAdmin();
        String accessToken = extractJsonField(loginResult.getResponse().getContentAsString(), "accessToken");
        String refreshRaw = extractCookieValue(loginResult, "chores_refresh_token");
        String newPass = "BrandNewStrongPassword456!";

        mockMvc.perform(post("/api/v1.0/auth/change-password")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"" + ADMIN_PASS + "\",\"newPassword\":\"" + newPass + "\"}"))
                .andExpect(status().isNoContent());

        // Old refresh cookie revoked
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", refreshRaw)))
                .andExpect(status().isUnauthorized());

        // Old password fails
        mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASS + "\"}"))
                .andExpect(status().isUnauthorized());

        // New password succeeds
        mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + newPass + "\"}"))
                .andExpect(status().isOk());
    }

    private MvcResult loginAdmin() throws Exception {
        return mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASS + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
    }

    static String extractJsonField(String json, String fieldName) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(fieldName) + "\"\\s*:\\s*\"([^\"]+)\"");
        Matcher m = p.matcher(json);
        assertTrue(m.find(), "Expected JSON field '" + fieldName + "' in " + json);
        return m.group(1);
    }

    static String extractCookieValue(MvcResult result, String cookieName) {
        for (String header : result.getResponse().getHeaders(HttpHeaders.SET_COOKIE)) {
            if (header.startsWith(cookieName + "=")) {
                String rest = header.substring((cookieName + "=").length());
                int semi = rest.indexOf(';');
                return semi >= 0 ? rest.substring(0, semi) : rest;
            }
        }
        return null;
    }
}
