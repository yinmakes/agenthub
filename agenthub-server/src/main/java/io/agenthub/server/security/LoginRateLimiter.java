package io.agenthub.server.security;

import java.util.Locale;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内登录失败限流器：同时维护 {@code (IP, 用户名)} 维度与 {@code IP} 维度（防撞库枚举），
 * 达到阈值后在锁定期内返回剩余等待秒数（HTTP 429）。
 */
final class LoginRateLimiter {
    private static final int MAX_BUCKETS = 2000;

    private final int maxAttempts;
    private final int ipMaxAttempts;
    private final long windowMs;
    private final long lockMs;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    LoginRateLimiter(int maxAttempts, long windowMs, long lockMs) {
        this.maxAttempts = Math.max(1, maxAttempts);
        this.ipMaxAttempts = Math.max(this.maxAttempts * 4, 20);
        this.windowMs = Math.max(1_000L, windowMs);
        this.lockMs = Math.max(1_000L, lockMs);
    }

    synchronized OptionalLong retryAfterSeconds(String clientIp, String username) {
        long now = System.currentTimeMillis();
        long waitMs = Math.max(
                remainingLockMs(userKey(clientIp, username), now),
                remainingLockMs(ipKey(clientIp), now));
        if (waitMs <= 0L) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(Math.max(1L, (waitMs + 999L) / 1000L));
    }

    synchronized void recordFailure(String clientIp, String username) {
        long now = System.currentTimeMillis();
        bump(userKey(clientIp, username), maxAttempts, now);
        bump(ipKey(clientIp), ipMaxAttempts, now);
        if (buckets.size() > MAX_BUCKETS) {
            purgeExpiredLocked(now);
        }
    }

    synchronized void recordSuccess(String clientIp, String username) {
        buckets.remove(userKey(clientIp, username));
    }

    synchronized void clearUsername(String username) {
        if (username == null || username.isBlank()) return;
        String suffix = "|" + normalizeUsername(username);
        buckets.keySet().removeIf(key -> key.endsWith(suffix));
    }

    synchronized void purgeExpired() {
        purgeExpiredLocked(System.currentTimeMillis());
    }

    private void bump(String key, int threshold, long now) {
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(now));
        if (bucket.lockedUntilMs > now) {
            return;
        }
        if (now - bucket.windowStartMs >= windowMs) {
            bucket.windowStartMs = now;
            bucket.failures = 0;
            bucket.lockedUntilMs = 0L;
        }
        bucket.failures++;
        if (bucket.failures >= threshold) {
            bucket.lockedUntilMs = now + lockMs;
        }
    }

    private long remainingLockMs(String key, long now) {
        Bucket bucket = buckets.get(key);
        if (bucket == null) return 0L;
        if (bucket.lockedUntilMs > now) {
            return bucket.lockedUntilMs - now;
        }
        if (now - bucket.windowStartMs >= windowMs) {
            buckets.remove(key, bucket);
        }
        return 0L;
    }

    private void purgeExpiredLocked(long now) {
        buckets.entrySet().removeIf(entry -> {
            Bucket bucket = entry.getValue();
            return bucket.lockedUntilMs <= now && (now - bucket.windowStartMs >= windowMs);
        });
    }

    private static String userKey(String clientIp, String username) {
        return normalizeIp(clientIp) + "|" + normalizeUsername(username);
    }

    private static String ipKey(String clientIp) {
        return normalizeIp(clientIp) + "|";
    }

    private static String normalizeIp(String clientIp) {
        return clientIp == null || clientIp.isBlank() ? "unknown" : clientIp.strip();
    }

    private static String normalizeUsername(String username) {
        return username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
    }

    private static final class Bucket {
        long windowStartMs;
        int failures;
        long lockedUntilMs;

        Bucket(long windowStartMs) {
            this.windowStartMs = windowStartMs;
        }
    }
}
