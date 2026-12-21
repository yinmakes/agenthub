package io.agenthub.server.execution;

import io.agenthub.server.execution.ConversationService.ConversationSummary;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

/**
 * 多轮对话会话持久化存储（兼容 H2 与 PostgreSQL）。
 */
@Repository
class ConversationStore {
    private final JdbcTemplate jdbc;

    ConversationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insert(ConversationRow row) {
        jdbc.update("""
                        INSERT INTO conversations (
                            id, title, agent_id, agent_name, owner_id,
                            created_at, updated_at, updated_epoch_ms
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                row.id(), row.title(), row.agentId(), row.agentName(), row.ownerId(),
                row.createdAt(), row.updatedAt(), row.updatedEpochMs());
    }

    List<ConversationSummary> list(String ownerId, String agentId, int limit) {
        int capped = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 100));
        var sql = new StringBuilder("""
                SELECT c.id, c.title, c.agent_id, c.agent_name, c.owner_id,
                       c.created_at, c.updated_at, c.updated_epoch_ms,
                       (SELECT COUNT(1) FROM runs r WHERE r.conversation_id = c.id) AS turn_count,
                       (SELECT r.status FROM runs r WHERE r.conversation_id = c.id
                        ORDER BY r.created_epoch_ms DESC, r.id DESC LIMIT 1) AS last_status
                FROM conversations c
                WHERE 1 = 1
                """);
        var params = new ArrayList<>();
        if (ownerId != null && !ownerId.isBlank()) {
            sql.append(" AND c.owner_id = ?");
            params.add(ownerId.strip());
        }
        if (agentId != null && !agentId.isBlank()) {
            sql.append(" AND c.agent_id = ?");
            params.add(agentId.strip());
        }
        sql.append(" ORDER BY c.updated_epoch_ms DESC, c.id DESC LIMIT ?");
        params.add(capped);
        return jdbc.query(sql.toString(), this::mapSummary, params.toArray());
    }

    Optional<ConversationSummary> find(String id) {
        return jdbc.query("""
                        SELECT c.id, c.title, c.agent_id, c.agent_name, c.owner_id,
                               c.created_at, c.updated_at, c.updated_epoch_ms,
                               (SELECT COUNT(1) FROM runs r WHERE r.conversation_id = c.id) AS turn_count,
                               (SELECT r.status FROM runs r WHERE r.conversation_id = c.id
                                ORDER BY r.created_epoch_ms DESC, r.id DESC LIMIT 1) AS last_status
                        FROM conversations c
                        WHERE c.id = ?
                        """,
                this::mapSummary, id).stream().findFirst();
    }

    ConversationSummary require(String id) {
        if (id == null || id.isBlank() || id.length() > 120) {
            throw new IllegalArgumentException("缺少有效对话标识");
        }
        return find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "对话不存在：" + id));
    }

    void updateTitle(String id, String title, String updatedAt, long updatedEpochMs) {
        jdbc.update("UPDATE conversations SET title = ?, updated_at = ?, updated_epoch_ms = ? WHERE id = ?",
                title, updatedAt, updatedEpochMs, id);
    }

    void touch(String id, String updatedAt, long updatedEpochMs) {
        jdbc.update("UPDATE conversations SET updated_at = ?, updated_epoch_ms = ? WHERE id = ?",
                updatedAt, updatedEpochMs, id);
    }

    void delete(String id) {
        jdbc.update("DELETE FROM conversations WHERE id = ?", id);
    }

    private ConversationSummary mapSummary(ResultSet rs, int rowNum) throws SQLException {
        return new ConversationSummary(
                rs.getString("id"),
                rs.getString("title"),
                rs.getString("agent_id"),
                rs.getString("agent_name"),
                rs.getString("owner_id"),
                rs.getString("created_at"),
                rs.getString("updated_at"),
                rs.getLong("updated_epoch_ms"),
                rs.getInt("turn_count"),
                rs.getString("last_status"));
    }

    record ConversationRow(String id, String title, String agentId, String agentName, String ownerId,
                           String createdAt, String updatedAt, long updatedEpochMs) {}
}
