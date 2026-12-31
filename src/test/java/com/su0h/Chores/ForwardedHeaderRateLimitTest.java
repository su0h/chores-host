package com.su0h.Chores;

import com.su0h.Chores.auth.LoginRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:fwdratedb;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;NON_KEYWORDS=VALUE,KEY",
        "server.forward-headers-strategy=native",
        "auth.rate-limit.max-attempts=3",
        "auth.rate-limit.window-seconds=60"
})
class ForwardedHeaderRateLimitTest {

    @LocalServerPort
    private int port;

    @Autowired
    private LoginRateLimiter loginRateLimiter;

    @BeforeEach
    void resetLimiter() {
        loginRateLimiter.resetAll();
    }

    @Test
    void trustedProxy_isolatesRateLimitBucketsByForwardedClientIp() {
        RestClient client = RestClient.create("http://127.0.0.1:" + port);

        for (int i = 0; i < 3; i++) {
            assertEquals(401, postInvalidLogin(client, "203.0.113.10"));
        }
        assertEquals(429, postInvalidLogin(client, "203.0.113.10"));

        // Different client IP behind the same trusted proxy gets its own bucket
        assertEquals(401, postInvalidLogin(client, "203.0.113.20"));
    }

    private static int postInvalidLogin(RestClient client, String forwardedIp) {
        Integer status = client.post()
                .uri("/api/v1.0/auth/login")
                .header("X-Forwarded-For", forwardedIp)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"username\":\"unknownuser\",\"password\":\"WrongPassword!\"}")
                .exchange((req, res) -> res.getStatusCode().value());
        return status == null ? -1 : status;
    }
}
