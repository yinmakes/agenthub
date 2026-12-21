package io.agenthub.server.security;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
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

    AuthService(JdbcTemplate jdbc, AuditService audit,
                @Value("${agenthub.auth.enabled:false}") boolean enabled,
                @Value("${agenthub.auth.admin-user:}") String bootstrapAdminUser,
                @Value("${agenthub.auth.admin-password:}") String bootstrapAdminPassword,
                @Value("${agenthub.auth.session-hours:24}") int sessionHours) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.enabled = enabled;
        this.bootstrapAdminUser = bootstrapAdminUser == null ? "" : bootstrapAdminUser.strip();
        this.bootstrapAdminPassword = bootstrapAdminPassword == null ? "" : bootstrapAdminPassword;
        this.sessionDurationMs = Duration.ofHours(Math.max(1, Math.min(sessionHours, 168))).toMillis();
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
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请输入用户名和密码");
        }
        String normalized = username.strip();
        var found = jdbc.query("SELECT * FROM users WHERE username = ?", this::mapRecord, normalized)
                .stream().findFirst();
        if (found.isEmpty() || !found.get().info().enabled() || !PasswordHasher.verify(password, found.get().passwordHash())) {
            audit.record(new UserInfo(null, normalized, normalized, "ANONYMOUS", false, null),
                    "LOGIN", "user", normalized, "FAILED", "用户名或密码错误，或账号已停用");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        UserInfo user = found.get().info();
        String token = PasswordHasher.newToken();
        long expiresAt = System.currentTimeMillis() + sessionDurationMs;
        jdbc.update("INSERT INTO user_sessions (token_hash, user_id, expires_at_ms, created_at) VALUES (?, ?, ?, ?)",
                PasswordHasher.sha256Hex(token), user.id(), expiresAt, Instant.now().toString());
        audit.record(user, "LOGIN", "user", user.id(), "SUCCESS", "登录成功");
        return new LoginResult(token, user);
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

    public record LoginResult(String token, UserInfo user) {}
}
