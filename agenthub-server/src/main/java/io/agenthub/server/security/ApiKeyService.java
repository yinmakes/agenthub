package io.agenthub.server.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.server.security.AccessControl.Actor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 开放 API Key 管理与认证服务：仅保存 SHA-256 哈希与脱敏前缀，明文密钥仅在创建时返回一次。
 */
@Service
public class ApiKeyService {
    private static final String KEY_PREFIX = "ahk_";
    private static final int MAX_AGENT_IDS = 50;
    private static final int MAX_EXPIRE_DAYS = 3650;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditService audit;

    ApiKeyService(JdbcTemplate jdbc, ObjectMapper json, AuditService audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
    }

    public List<ApiKeySummary> list(Actor actor) {
        if (!actor.authEnabled() || actor.isAdmin()) {
            return jdbc.query("SELECT * FROM api_keys ORDER BY created_epoch_ms DESC, id DESC", this::mapSummary);
        }
        return jdbc.query("SELECT * FROM api_keys WHERE owner_id = ? ORDER BY created_epoch_ms DESC, id DESC",
                this::mapSummary, actor.userId());
    }

    public ApiKeyCreated create(String name, List<String> allowedAgentIds, Integer expiresInDays, Actor actor) {
        String cleanName = normalizeName(name);
        List<String> cleanAgents = normalizeAgentIds(allowedAgentIds);
        Long expiresAtMs = null;
        String expiresAt = null;
        if (expiresInDays != null) {
            if (expiresInDays < 1 || expiresInDays > MAX_EXPIRE_DAYS) {
                throw new IllegalArgumentException("有效期天数须为 1 至 " + MAX_EXPIRE_DAYS + " 天，或留空表示永久有效");
            }
            expiresAtMs = System.currentTimeMillis() + Duration.ofDays(expiresInDays).toMillis();
            expiresAt = Instant.ofEpochMilli(expiresAtMs).toString();
        }
        String rawKey = KEY_PREFIX + PasswordHasher.newToken();
        String keyHash = PasswordHasher.sha256Hex(rawKey);
        String prefix = rawKey.substring(0, 12) + "…" + rawKey.substring(rawKey.length() - 4);
        String id = UUID.randomUUID().toString();
        String ownerId = actor.authEnabled() ? actor.userId() : "";
        long nowEpoch = System.currentTimeMillis();
        String createdAt = Instant.ofEpochMilli(nowEpoch).toString();
        jdbc.update("""
                        INSERT INTO api_keys (
                            id, name, key_prefix, key_hash, owner_id, allowed_agent_ids_json,
                            enabled, expires_at_ms, expires_at, last_used_at, created_at, created_epoch_ms
                        ) VALUES (?, ?, ?, ?, ?, ?, TRUE, ?, ?, NULL, ?, ?)
                        """,
                id, cleanName, prefix, keyHash, ownerId, writeIds(cleanAgents),
                expiresAtMs, expiresAt, createdAt, nowEpoch);
        audit.record(toUserInfo(actor), "API_KEY_CREATE", "api_key", id, "SUCCESS", "创建 API Key " + cleanName);
        var summary = new ApiKeySummary(id, cleanName, prefix, ownerId, cleanAgents, true, expiresAt, false, null, createdAt);
        return new ApiKeyCreated(summary, rawKey);
    }

    public ApiKeySummary update(String id, String name, List<String> allowedAgentIds, Boolean enabled, Actor actor) {
        ApiKeySummary existing = requireOwned(id, actor, "无权修改其他用户的 API Key");
        String nextName = (name == null || name.isBlank()) ? existing.name() : normalizeName(name);
        List<String> nextAgents = allowedAgentIds == null ? existing.allowedAgentIds() : normalizeAgentIds(allowedAgentIds);
        boolean nextEnabled = enabled == null ? existing.enabled() : enabled;
        jdbc.update("UPDATE api_keys SET name = ?, allowed_agent_ids_json = ?, enabled = ? WHERE id = ?",
                nextName, writeIds(nextAgents), nextEnabled, id);
        audit.record(toUserInfo(actor), "API_KEY_UPDATE", "api_key", id, "SUCCESS",
                "更新 API Key " + nextName + (nextEnabled ? "（启用）" : "（停用）"));
        return requireSummary(id);
    }

    public void delete(String id, Actor actor) {
        ApiKeySummary existing = requireOwned(id, actor, "无权删除其他用户的 API Key");
        jdbc.update("DELETE FROM api_keys WHERE id = ?", id);
        audit.record(toUserInfo(actor), "API_KEY_DELETE", "api_key", id, "SUCCESS", "删除 API Key " + existing.name());
    }

    public Optional<ApiKeyPrincipal> authenticate(String rawKey, boolean authEnabled) {
        if (rawKey == null || rawKey.isBlank()) return Optional.empty();
        String trimmed = rawKey.strip();
        String keyHash = PasswordHasher.sha256Hex(trimmed);
        var found = jdbc.query("SELECT * FROM api_keys WHERE key_hash = ?", this::mapRecord, keyHash)
                .stream().findFirst();
        if (found.isEmpty()) return Optional.empty();
        ApiKeyRecord record = found.get();
        ApiKeySummary summary = record.summary();
        long now = System.currentTimeMillis();
        if (!summary.enabled() || (record.expiresAtMs() != null && record.expiresAtMs() <= now)) {
            return Optional.empty();
        }
        AuthService.UserInfo owner = null;
        if (authEnabled) {
            if (summary.ownerId() == null || summary.ownerId().isBlank()) {
                return Optional.empty();
            }
            var userOpt = jdbc.query(
                    "SELECT id, username, display_name, role, enabled, created_at FROM users WHERE id = ? AND enabled = TRUE",
                    (rs, row) -> new AuthService.UserInfo(
                            rs.getString("id"), rs.getString("username"), rs.getString("display_name"),
                            rs.getString("role"), rs.getBoolean("enabled"), rs.getString("created_at")),
                    summary.ownerId()).stream().findFirst();
            if (userOpt.isEmpty()) {
                return Optional.empty();
            }
            owner = userOpt.get();
        }
        jdbc.update("UPDATE api_keys SET last_used_at = ? WHERE id = ?", Instant.ofEpochMilli(now).toString(), summary.id());
        return Optional.of(new ApiKeyPrincipal(summary, owner));
    }

    private ApiKeySummary requireOwned(String id, Actor actor, String forbiddenMessage) {
        ApiKeySummary existing = requireSummary(id);
        if (actor.authEnabled() && !actor.isAdmin() && !actor.owns(existing.ownerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, forbiddenMessage);
        }
        return existing;
    }

    private ApiKeySummary requireSummary(String id) {
        if (id == null || id.isBlank() || id.length() > 120) {
            throw new IllegalArgumentException("缺少有效的 API Key 标识");
        }
        return jdbc.query("SELECT * FROM api_keys WHERE id = ?", this::mapSummary, id)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "API Key 不存在"));
    }

    private ApiKeySummary mapSummary(ResultSet rs, int row) throws SQLException {
        return mapRecord(rs, row).summary();
    }

    private ApiKeyRecord mapRecord(ResultSet rs, int row) throws SQLException {
        Object expObj = rs.getObject("expires_at_ms");
        Long expiresAtMs = expObj == null ? null : ((Number) expObj).longValue();
        boolean expired = expiresAtMs != null && expiresAtMs <= System.currentTimeMillis();
        var summary = new ApiKeySummary(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("key_prefix"),
                rs.getString("owner_id"),
                readIds(rs.getString("allowed_agent_ids_json")),
                rs.getBoolean("enabled"),
                rs.getString("expires_at"),
                expired,
                rs.getString("last_used_at"),
                rs.getString("created_at"));
        return new ApiKeyRecord(summary, expiresAtMs);
    }

    private static String normalizeName(String name) {
        if (name == null || name.isBlank() || name.strip().length() > 120) {
            throw new IllegalArgumentException("API Key 名称须为 1 至 120 字符");
        }
        return name.strip();
    }

    private static List<String> normalizeAgentIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        var unique = new LinkedHashSet<String>();
        for (String id : ids) {
            if (id == null || id.isBlank()) continue;
            unique.add(id.strip());
        }
        if (unique.size() > MAX_AGENT_IDS) {
            throw new IllegalArgumentException("单个 API Key 最多绑定 " + MAX_AGENT_IDS + " 个智能体");
        }
        return List.copyOf(new ArrayList<>(unique));
    }

    private String writeIds(List<String> ids) {
        try {
            return json.writeValueAsString(ids == null ? List.of() : ids);
        } catch (Exception e) {
            throw new IllegalStateException("无法序列化授权智能体列表", e);
        }
    }

    private List<String> readIds(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            List<String> parsed = json.readValue(raw, new TypeReference<>() {});
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static AuthService.UserInfo toUserInfo(Actor actor) {
        if (actor == null || !actor.authEnabled()) {
            return new AuthService.UserInfo("", "local", "local", "ADMIN", true, null);
        }
        return new AuthService.UserInfo(actor.userId(), actor.username(), actor.username(), actor.role(), true, null);
    }

    private record ApiKeyRecord(ApiKeySummary summary, Long expiresAtMs) {}

    public record ApiKeySummary(String id, String name, String keyPrefix, String ownerId,
                                List<String> allowedAgentIds, boolean enabled, String expiresAt,
                                boolean expired, String lastUsedAt, String createdAt) {
        public ApiKeySummary {
            allowedAgentIds = allowedAgentIds == null ? List.of() : List.copyOf(allowedAgentIds);
            ownerId = AccessControl.defaultStoredOwner(ownerId);
        }

        public boolean allowsAgent(String agentId) {
            return allowedAgentIds.isEmpty() || (agentId != null && allowedAgentIds.contains(agentId));
        }
    }

    public record ApiKeyCreated(ApiKeySummary key, String secretKey) {}

    public record ApiKeyPrincipal(ApiKeySummary key, AuthService.UserInfo owner) {}
}
