package com.su0h.Chores;

import com.su0h.Chores.auth.LoginRateLimiter;
import com.su0h.Chores.auth.entities.AdminUser;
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

        // Valid refresh rotates cookie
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

        // Replay of the ALREADY ROTATED firstRefreshRaw fails AND revokes the entire family!
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", firstRefreshRaw)))
                .andExpect(status().isUnauthorized());

        // Now even the legitimate secondRefreshRaw must be rejected because its family was revoked!
        mockMvc.perform(post("/api/v1.0/auth/refresh")
                        .header(CSRF_HEADER, CSRF_VALUE)
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie("chores_refresh_token", secondRefreshRaw)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void logoutRevokesSessionFamilyAndClearsCookie() throws Exception {
        MvcResult loginResult = mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASS + "\"}"))
                .andExpect(status().isOk())
                .andReturn();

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

        // Even correct password is now rejected while locked
        mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASS + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message", containsString("locked")));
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
        MvcResult loginResult = mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASS + "\"}"))
                .andExpect(status().isOk())
                .andReturn();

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
