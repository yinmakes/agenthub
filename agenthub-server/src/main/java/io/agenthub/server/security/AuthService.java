package io.agenthub.server.security;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AuthService implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(AuthService.class);
    static final Set<String> ROLES = Set.of("ADMIN", "BUILDER", "VIEWER");
    static final String COOKIE_NAME = "AGENTHUB_SESSION";

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final boolean enabled;
    private final String bootstrapAdminUser;
    private final String bootstrapAdminPassword;
    private final long sessionDurationMs;
    private final LoginRateLimiter rateLimiter;

    AuthService(JdbcTemplate jdbc, AuditService audit,
                @Value("${agenthub.auth.enabled:false}") boolean enabled,
                @Value("${agenthub.auth.admin-user:}") String bootstrapAdminUser,
                @Value("${agenthub.auth.admin-password:}") String bootstrapAdminPassword,
                @Value("${agenthub.auth.session-hours:24}") int sessionHours,
                @Value("${agenthub.auth.login-max-attempts:5}") int loginMaxAttempts,
                @Value("${agenthub.auth.login-window-minutes:15}") int loginWindowMinutes,
                @Value("${agenthub.auth.login-lock-minutes:15}") int loginLockMinutes) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.enabled = enabled;
        this.bootstrapAdminUser = bootstrapAdminUser == null ? "" : bootstrapAdminUser.strip();
        this.bootstrapAdminPassword = bootstrapAdminPassword == null ? "" : bootstrapAdminPassword;
        this.sessionDurationMs = Duration.ofHours(Math.max(1, Math.min(sessionHours, 168))).toMillis();
        this.rateLimiter = new LoginRateLimiter(
                Math.max(1, loginMaxAttempts),
                Duration.ofMinutes(Math.max(1, loginWindowMinutes)).toMillis(),
                Duration.ofMinutes(Math.max(1, loginLockMinutes)).toMillis());
    }

    @Override
    public void run(ApplicationArguments args) {
        jdbc.update("DELETE FROM user_sessions WHERE expires_at_ms < ?", System.currentTimeMillis());
        if (!enabled) return;
        Integer count = jdbc.queryForObject("SELECT COUNT(1) FROM users", Integer.class);
        if (count != null && count > 0) return;
        if (bootstrapAdminUser.isBlank() || bootstrapAdminPassword.isBlank()) {
            LOG.warn("Auth is enabled but no users exist; configure AGENTHUB_ADMIN_USER and AGENTHUB_ADMIN_PASSWORD to bootstrap admin");
            return;
        }
        if (bootstrapAdminPassword.length() < 8) {
            throw new IllegalStateException("初始管理员密码长度须不少于 8 位");
        }
        createUser(bootstrapAdminUser, "系统管理员", bootstrapAdminPassword, "ADMIN", null);
        LOG.info("Bootstrapped initial ADMIN user '{}'", bootstrapAdminUser);
    }

    public boolean enabled() {
        return enabled;
    }

    public int sessionMaxAgeSeconds() {
        return (int) (sessionDurationMs / 1000L);
    }

    public LoginResult login(String username, String password) {
        return login(username, password, "unknown");
    }

    public LoginResult login(String username, String password, String clientIp) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请输入用户名和密码");
        }
        String normalized = username.strip();
        String safeIp = clientIp == null || clientIp.isBlank() ? "unknown" : clientIp.strip();
        var waitSeconds = rateLimiter.retryAfterSeconds(safeIp, normalized);
        if (waitSeconds.isPresent()) {
            audit.record(new UserInfo(null, normalized, normalized, "ANONYMOUS", false, null),
                    "LOGIN", "user", normalized, "DENIED", "触发登录频率限制（" + safeIp + "）");
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, formatLockMessage(waitSeconds.getAsLong()));
        }
        var found = jdbc.query("SELECT * FROM users WHERE username = ?", this::mapRecord, normalized)
                .stream().findFirst();
        if (found.isEmpty() || !found.get().info().enabled() || !PasswordHasher.verify(password, found.get().passwordHash())) {
            rateLimiter.recordFailure(safeIp, normalized);
            audit.record(new UserInfo(null, normalized, normalized, "ANONYMOUS", false, null),
                    "LOGIN", "user", normalized, "FAILED", "用户名或密码错误，或账号已停用");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        rateLimiter.recordSuccess(safeIp, normalized);
        UserInfo user = found.get().info();
        String token = PasswordHasher.newToken();
        long expiresAt = System.currentTimeMillis() + sessionDurationMs;
        jdbc.update("INSERT INTO user_sessions (token_hash, user_id, expires_at_ms, created_at) VALUES (?, ?, ?, ?)",
                PasswordHasher.sha256Hex(token), user.id(), expiresAt, Instant.now().toString());
        audit.record(user, "LOGIN", "user", user.id(), "SUCCESS", "登录成功");
        return new LoginResult(token, user);
    }

    public void changePassword(UserInfo actor, String currentPassword, String newPassword, String currentRawToken) {
        if (actor == null || actor.id() == null || actor.id().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        if (currentPassword == null || currentPassword.isBlank()) {
            throw new IllegalArgumentException("请输入当前密码");
        }
        if (newPassword == null || newPassword.length() < 8 || newPassword.length() > 128) {
            throw new IllegalArgumentException("新密码长度须为 8 至 128 位");
        }
        if (newPassword.equals(currentPassword)) {
            throw new IllegalArgumentException("新密码不能与当前密码相同");
        }
        var found = jdbc.query("SELECT * FROM users WHERE id = ? AND enabled = TRUE", this::mapRecord, actor.id())
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "账号不存在或已停用"));
        if (!PasswordHasher.verify(currentPassword, found.passwordHash())) {
            audit.record(actor, "PASSWORD_CHANGE", "user", actor.id(), "FAILED", "当前密码不正确");
            throw new IllegalArgumentException("当前密码不正确");
        }
        jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?", PasswordHasher.hash(newPassword), actor.id());
        if (currentRawToken != null && !currentRawToken.isBlank()) {
            jdbc.update("DELETE FROM user_sessions WHERE user_id = ? AND token_hash <> ?",
                    actor.id(), PasswordHasher.sha256Hex(currentRawToken));
        } else {
            jdbc.update("DELETE FROM user_sessions WHERE user_id = ?", actor.id());
        }
        rateLimiter.clearUsername(found.info().username());
        audit.record(actor, "PASSWORD_CHANGE", "user", actor.id(), "SUCCESS", "用户自助修改密码");
    }

    @Scheduled(fixedDelayString = "PT1H")
    void purgeExpiredSessions() {
        jdbc.update("DELETE FROM user_sessions WHERE expires_at_ms < ?", System.currentTimeMillis());
        rateLimiter.purgeExpired();
    }

    private static String formatLockMessage(long waitSeconds) {
        if (waitSeconds >= 60L) {
            long minutes = (waitSeconds + 59L) / 60L;
            return "登录失败次数过多，请 " + minutes + " 分钟后再试";
        }
        return "登录失败次数过多，请 " + waitSeconds + " 秒后再试";
    }

    public void logout(String rawToken, UserInfo actor) {
        if (rawToken != null && !rawToken.isBlank()) {
            jdbc.update("DELETE FROM user_sessions WHERE token_hash = ?", PasswordHasher.sha256Hex(rawToken));
        }
        if (actor != null) {
            audit.record(actor, "LOGOUT", "user", actor.id(), "SUCCESS", "退出登录");
        }
    }

    public Optional<UserInfo> resolveSession(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) return Optional.empty();
        long now = System.currentTimeMillis();
        return jdbc.query("""
                        SELECT u.id, u.username, u.display_name, u.role, u.enabled, u.created_at
                        FROM user_sessions s JOIN users u ON s.user_id = u.id
                        WHERE s.token_hash = ? AND s.expires_at_ms > ? AND u.enabled = TRUE
                        """,
                (rs, row) -> mapInfo(rs), PasswordHasher.sha256Hex(rawToken), now)
                .stream().findFirst();
    }

    public List<UserInfo> listUsers() {
        return jdbc.query("SELECT id, username, display_name, role, enabled, created_at FROM users ORDER BY created_at ASC",
                (rs, row) -> mapInfo(rs));
    }

    public List<UserBrief> listActiveDirectory() {
        return jdbc.query("SELECT id, username, display_name, role FROM users WHERE enabled = TRUE ORDER BY created_at ASC",
                (rs, row) -> new UserBrief(rs.getString("id"), rs.getString("username"),
                        rs.getString("display_name"), rs.getString("role")));
    }

    public Set<String> existingUserIds() {
        return new HashSet<>(jdbc.queryForList("SELECT id FROM users", String.class));
    }

    public UserInfo createUser(String username, String displayName, String password, String role, UserInfo actor) {
        if (username == null || !username.strip().matches("[A-Za-z0-9_.-]{3,64}")) {
            throw new IllegalArgumentException("用户名须为 3 至 64 位字母、数字、点、短横线或下划线");
        }
        if (password == null || password.length() < 8 || password.length() > 128) {
            throw new IllegalArgumentException("密码长度须为 8 至 128 位");
        }
        String normalizedRole = role == null ? "" : role.strip().toUpperCase();
        if (!ROLES.contains(normalizedRole)) {
            throw new IllegalArgumentException("角色须为 ADMIN、BUILDER 或 VIEWER");
        }
        String cleanUser = username.strip();
        String cleanDisplay = displayName == null || displayName.isBlank() ? cleanUser : displayName.strip();
        if (cleanDisplay.length() > 120) throw new IllegalArgumentException("显示名称最多 120 字符");
        String id = UUID.randomUUID().toString();
        String createdAt = Instant.now().toString();
        jdbc.update("INSERT INTO users (id, username, display_name, password_hash, role, enabled, created_at) VALUES (?, ?, ?, ?, ?, TRUE, ?)",
                id, cleanUser, cleanDisplay, PasswordHasher.hash(password), normalizedRole, createdAt);
        var info = new UserInfo(id, cleanUser, cleanDisplay, normalizedRole, true, createdAt);
        audit.record(actor, "USER_CREATE", "user", id, "SUCCESS", "创建用户 " + cleanUser + "（" + normalizedRole + "）");
        return info;
    }

    public UserInfo updateUser(String id, String displayName, String role, Boolean enabledFlag, String newPassword, UserInfo actor) {
        var existing = jdbc.query("SELECT id, username, display_name, role, enabled, created_at FROM users WHERE id = ?",
                (rs, row) -> mapInfo(rs), id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在"));
        String nextDisplay = displayName == null || displayName.isBlank() ? existing.displayName() : displayName.strip();
        String nextRole = role == null || role.isBlank() ? existing.role() : role.strip().toUpperCase();
        if (!ROLES.contains(nextRole)) throw new IllegalArgumentException("角色须为 ADMIN、BUILDER 或 VIEWER");
        boolean nextEnabled = enabledFlag == null ? existing.enabled() : enabledFlag;
        if (actor != null && actor.id().equals(id) && !nextEnabled) {
            throw new IllegalArgumentException("不能停用当前登录账号");
        }
        jdbc.update("UPDATE users SET display_name = ?, role = ?, enabled = ? WHERE id = ?",
                nextDisplay, nextRole, nextEnabled, id);
        if (newPassword != null && !newPassword.isBlank()) {
            if (newPassword.length() < 8 || newPassword.length() > 128) {
                throw new IllegalArgumentException("新密码长度须为 8 至 128 位");
            }
            jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?", PasswordHasher.hash(newPassword), id);
            rateLimiter.clearUsername(existing.username());
        }
        if (!nextEnabled) {
            jdbc.update("DELETE FROM user_sessions WHERE user_id = ?", id);
        }
        audit.record(actor, "USER_UPDATE", "user", id, "SUCCESS", "更新用户 " + existing.username());
        return new UserInfo(id, existing.username(), nextDisplay, nextRole, nextEnabled, existing.createdAt());
    }

    private UserRecord mapRecord(ResultSet rs, int row) throws SQLException {
        return new UserRecord(mapInfo(rs), rs.getString("password_hash"));
    }

    private static UserInfo mapInfo(ResultSet rs) throws SQLException {
        return new UserInfo(rs.getString("id"), rs.getString("username"), rs.getString("display_name"),
                rs.getString("role"), rs.getBoolean("enabled"), rs.getString("created_at"));
    }

    private record UserRecord(UserInfo info, String passwordHash) {}

    public record UserInfo(String id, String username, String displayName, String role, boolean enabled, String createdAt) {}

    public record UserBrief(String id, String username, String displayName, String role) {}

    public record LoginResult(String token, UserInfo user) {}
}
