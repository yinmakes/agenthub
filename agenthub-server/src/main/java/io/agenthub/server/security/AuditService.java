package io.agenthub.server.security;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 操作审计日志：记录登录/登出、配置变更、用户管理与越权拒绝事件。 */
@Service
public class AuditService {
    private final JdbcTemplate jdbc;

    AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(AuthService.UserInfo actor, String action, String resourceType, String resourceId,
                       String outcome, String detail) {
        long now = System.currentTimeMillis();
        String safeDetail = detail == null ? null : detail.substring(0, Math.min(500, detail.length()));
        jdbc.update("""
                        INSERT INTO audit_logs (
                            id, actor_id, actor_name, action, resource_type, resource_id,
                            outcome, detail, created_at, created_epoch_ms
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                UUID.randomUUID().toString(),
                actor == null ? null : actor.id(),
                actor == null ? "anonymous" : actor.username(),
                action, resourceType, resourceId, outcome, safeDetail,
                Instant.ofEpochMilli(now).toString(), now);
    }

    public List<AuditEntry> recent(int limit) {
        int capped = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        return jdbc.query("""
                        SELECT id, actor_id, actor_name, action, resource_type, resource_id,
                               outcome, detail, created_at
                        FROM audit_logs ORDER BY created_epoch_ms DESC LIMIT ?
                        """,
                (rs, row) -> new AuditEntry(
                        rs.getString("id"), rs.getString("actor_id"), rs.getString("actor_name"),
                        rs.getString("action"), rs.getString("resource_type"), rs.getString("resource_id"),
                        rs.getString("outcome"), rs.getString("detail"), rs.getString("created_at")),
                capped);
    }

    public record AuditEntry(String id, String actorId, String actorName, String action,
                             String resourceType, String resourceId, String outcome,
                             String detail, String createdAt) {}
}
