package com.su0h.Chores.auth;

import com.su0h.Chores.exceptions.RateLimitExceededException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class LoginRateLimiter {
    private final AuthProperties authProperties;
    private final ConcurrentHashMap<String, Deque<Instant>> attemptsByIp = new ConcurrentHashMap<>();

    public LoginRateLimiter(AuthProperties authProperties) {
        this.authProperties = authProperties;
    }

    public void checkAndRecord(String ipAddress) {
        String key = (ipAddress == null || ipAddress.isBlank()) ? "unknown" : ipAddress;
        int maxAttempts = authProperties.getRateLimit().getMaxAttempts();
        Duration window = Duration.ofSeconds(authProperties.getRateLimit().getWindowSeconds());
        Instant now = Instant.now();
        Instant cutoff = now.minus(window);

        Deque<Instant> timestamps = attemptsByIp.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst().isBefore(cutoff)) {
                timestamps.removeFirst();
            }
            if (timestamps.size() >= maxAttempts) {
                Instant oldest = timestamps.peekFirst();
                long retryAfter = Math.max(1L, Duration.between(now, oldest.plus(window)).toSeconds());
                throw new RateLimitExceededException(
                        "Too many login attempts. Please wait before trying again.",
                        retryAfter
                );
            }
            timestamps.addLast(now);
        }
    }

    public void clear(String ipAddress) {
        if (ipAddress != null && !ipAddress.isBlank()) {
            attemptsByIp.remove(ipAddress);
        }
    }

    public void resetAll() {
        attemptsByIp.clear();
    }
}
