package io.agenthub.server.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.runtime.api.RunEvent;
import io.agenthub.server.execution.ExecutionService.Run;
import io.agenthub.server.execution.ExecutionService.RunSnapshot;
import io.agenthub.server.execution.ExecutionService.RunSummary;
import io.agenthub.server.storage.Catalog;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 运行存储：主表 {@code runs} 支持索引恢复、分页筛选与汇总；
 * 不可变配置快照单独存 {@code run_snapshots}；
 * 执行轨迹按 {@code run_events} 追加写入，不再每次事件重写整条 JSON。
 * 同时兼容读取早期存于 {@code catalog(kind='run')} 的历史记录。
 */
@Repository
class RunStore {
    private static final Logger LOG = LoggerFactory.getLogger(RunStore.class);
    static final Catalog.Kind<Run> LEGACY_RUNS = new Catalog.Kind<>("run", Run.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Catalog catalog;

    RunStore(JdbcTemplate jdbc, ObjectMapper json, Catalog catalog) {
        this.jdbc = jdbc;
        this.json = json;
        this.catalog = catalog;
    }

    @Transactional
    void insertQueued(Run run, long createdEpochMs) {
        RunSnapshot spec = run.spec();
        jdbc.update("""
                        INSERT INTO runs (
                            id, status, agent_id, agent_name, skill_name, release_id, is_draft,
                            task, model, output, error, created_at, started_at, finished_at,
                            duration_ms, input_tokens, output_tokens, total_tokens,
                            eval_run_id, owner_id, created_epoch_ms, conversation_id,
                            parent_run_id, depth
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                run.id(), run.status(),
                spec == null || spec.agent() == null ? null : spec.agent().id(),
                spec == null || spec.agent() == null ? null : spec.agent().name(),
                spec == null || spec.release() == null ? null : spec.release().name(),
                spec == null || spec.release() == null ? null : spec.release().id(),
                Boolean.TRUE.equals(run.isDraft()),
                run.task(), run.model(), run.output(), run.error(),
                run.createdAt(), run.startedAt(), run.finishedAt(),
                run.durationMs(), run.inputTokens(), run.outputTokens(), run.totalTokens(),
                run.evalRunId(), run.ownerId(), createdEpochMs, run.conversationId(),
                run.parentRunId(), run.depth());
        if (spec != null) {
            jdbc.update("INSERT INTO run_snapshots (run_id, payload) VALUES (?, ?)", run.id(), writeJson(spec));
        }
    }

    void markRunning(String id, String startedAt) {
        jdbc.update("UPDATE runs SET status = 'RUNNING', started_at = ? WHERE id = ?", startedAt, id);
    }

    void appendEvent(String runId, int seq, RunEvent event) {
        jdbc.update("""
                        INSERT INTO run_events (
                            run_id, seq, kind, name, call_id, status,
                            input_text, output_text, truncated, duration_ms,
                            input_tokens, output_tokens, total_tokens, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                runId, seq,
                event.kind() == null || event.kind().isBlank() ? "TOOL" : event.kind(),
                event.tool(),
                event.callId(),
                event.status(),
                event.input(),
                event.output(),
                event.truncated(),
                event.durationMs(),
                event.inputTokens(),
                event.outputTokens(),
                event.totalTokens(),
                event.createdAt() == null || event.createdAt().isBlank() ? Instant.now().toString() : event.createdAt());
    }

    void complete(String id, String status, String model, String output, String error, String finishedAt,
                  Long durationMs, Integer inputTokens, Integer outputTokens, Integer totalTokens) {
        jdbc.update("""
                        UPDATE runs
                        SET status = ?, model = ?, output = ?, error = ?, finished_at = ?,
                            duration_ms = ?, input_tokens = ?, output_tokens = ?, total_tokens = ?
                        WHERE id = ?
                        """,
                status, model, output, error, finishedAt,
                durationMs, inputTokens, outputTokens, totalTokens, id);
    }

    /** 服务启动恢复：只按状态索引更新，不反序列化历史运行与快照。 */
    int interruptActive(String message, String finishedAt) {
        return jdbc.update(
                "UPDATE runs SET status = 'INTERRUPTED', error = ?, finished_at = ? WHERE status IN ('QUEUED', 'RUNNING')",
                message, finishedAt);
    }

    /** 将早期 {@code catalog(kind='run')} 中的记录幂等迁入新表；不删除原记录以便安全回滚。 */
    int migrateLegacyRuns() {
        List<Run> legacy = catalog.list(LEGACY_RUNS);
        int migrated = 0;
        for (Run run : legacy) {
            if (run == null || run.id() == null || exists(run.id())) continue;
            long epoch = parseEpochMs(run.createdAt());
            boolean interrupted = "QUEUED".equals(run.status()) || "RUNNING".equals(run.status());
            Run normalized = interrupted
                    ? new Run(run.id(), "INTERRUPTED", run.task(), run.createdAt(), run.spec(), run.trace(),
                            run.model(), run.output(), "服务重启时运行中断，可重新发起",
                            run.startedAt(), Instant.now().toString(), run.durationMs(),
                            run.inputTokens(), run.outputTokens(), run.totalTokens(),
                            run.evalRunId(), run.ownerId(), run.isDraft(), run.conversationId(),
                            run.parentRunId(), run.depth(), run.childRuns())
                    : run;
            insertQueued(normalized, epoch);
            List<RunEvent> events = normalized.trace() == null ? List.of() : normalized.trace();
            for (int i = 0; i < events.size(); i++) {
                appendEvent(normalized.id(), i + 1, events.get(i));
            }
            migrated++;
        }
        if (migrated > 0) LOG.info("Migrated {} legacy runs from catalog to runs/run_snapshots/run_events", migrated);
        return migrated;
    }

    List<RunSummary> recent(String status, String agentId, String query, int limit, Long beforeEpochMs, String ownerId) {
        int capped = Math.max(1, Math.min(limit <= 0 ? 25 : limit, 100));
        var sql = new StringBuilder("""
                SELECT id, status, task, created_at, agent_id, agent_name, model,
                       duration_ms, input_tokens, output_tokens, total_tokens,
                       eval_run_id, owner_id, is_draft, created_epoch_ms, conversation_id,
                       parent_run_id, depth
                FROM runs WHERE parent_run_id IS NULL
                """);
        var params = new ArrayList<>();
        if (ownerId != null && !ownerId.isBlank()) {
            sql.append(" AND owner_id = ?");
            params.add(ownerId.strip());
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            if ("ACTIVE".equalsIgnoreCase(status)) {
                sql.append(" AND status IN ('QUEUED', 'RUNNING')");
            } else if ("FAILED_ALL".equalsIgnoreCase(status)) {
                sql.append(" AND status IN ('FAILED', 'INTERRUPTED', 'CANCELLED')");
            } else {
                sql.append(" AND status = ?");
                params.add(status.strip().toUpperCase());
            }
        }
        if (agentId != null && !agentId.isBlank()) {
            sql.append(" AND agent_id = ?");
            params.add(agentId.strip());
        }
        if (query != null && !query.isBlank()) {
            String like = "%" + query.strip().toLowerCase() + "%";
            sql.append(" AND (LOWER(task) LIKE ? OR LOWER(COALESCE(agent_name, '')) LIKE ?)");
            params.add(like);
            params.add(like);
        }
        if (beforeEpochMs != null) {
            sql.append(" AND created_epoch_ms < ?");
            params.add(beforeEpochMs);
        }
        sql.append(" ORDER BY created_epoch_ms DESC, id DESC LIMIT ?");
        params.add(capped);
        return jdbc.query(sql.toString(), this::mapSummary, params.toArray());
    }

    Run require(String id) {
        if (id == null || id.isBlank() || id.length() > 120) {
            throw new IllegalArgumentException("缺少有效资源标识");
        }
        Optional<Run> found = find(id);
        if (found.isPresent()) return found.get();
        // 兼容直接写入 catalog(kind='run') 的历史数据（如测试夹具或回滚前数据）
        return catalog.require(LEGACY_RUNS, id);
    }

    List<Run> listByConversation(String conversationId) {
        return jdbc.query("""
                        SELECT id, status, task, created_at, model, output, error,
                               started_at, finished_at, duration_ms, input_tokens, output_tokens,
                               total_tokens, eval_run_id, owner_id, is_draft, conversation_id,
                               parent_run_id, depth
                        FROM runs
                        WHERE conversation_id = ? AND parent_run_id IS NULL
                        ORDER BY created_epoch_ms ASC, id ASC
                        """,
                (rs, row) -> mapRun(rs), conversationId);
    }

    List<RunSummary> listChildren(String parentRunId) {
        return jdbc.query("""
                        SELECT id, status, task, created_at, agent_id, agent_name, model,
                               duration_ms, input_tokens, output_tokens, total_tokens,
                               eval_run_id, owner_id, is_draft, created_epoch_ms, conversation_id,
                               parent_run_id, depth
                        FROM runs
                        WHERE parent_run_id = ?
                        ORDER BY created_epoch_ms ASC, id ASC
                        """,
                this::mapSummary, parentRunId);
    }

    boolean hasActiveInConversation(String conversationId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM runs WHERE conversation_id = ? AND status IN ('QUEUED', 'RUNNING')",
                Integer.class, conversationId);
        return count != null && count > 0;
    }

    void unlinkConversation(String conversationId) {
        jdbc.update("UPDATE runs SET conversation_id = NULL WHERE conversation_id = ?", conversationId);
    }

    private Optional<Run> find(String id) {
        return jdbc.query("""
                        SELECT id, status, task, created_at, model, output, error,
                               started_at, finished_at, duration_ms, input_tokens, output_tokens,
                               total_tokens, eval_run_id, owner_id, is_draft, conversation_id,
                               parent_run_id, depth
                        FROM runs WHERE id = ?
                        """,
                (rs, row) -> mapRun(rs), id).stream().findFirst();
    }

    private Run mapRun(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        RunSnapshot spec = loadSnapshot(id);
        List<RunEvent> events = loadEvents(id);
        List<RunSummary> children = listChildren(id);
        return new Run(
                id,
                rs.getString("status"),
                rs.getString("task"),
                rs.getString("created_at"),
                spec,
                events,
                rs.getString("model"),
                rs.getString("output"),
                rs.getString("error"),
                rs.getString("started_at"),
                rs.getString("finished_at"),
                nullableLong(rs, "duration_ms"),
                nullableInt(rs, "input_tokens"),
                nullableInt(rs, "output_tokens"),
                nullableInt(rs, "total_tokens"),
                rs.getString("eval_run_id"),
                rs.getString("owner_id"),
                rs.getBoolean("is_draft"),
                rs.getString("conversation_id"),
                rs.getString("parent_run_id"),
                rs.getInt("depth"),
                children);
    }

    private RunSnapshot loadSnapshot(String runId) {
        return jdbc.query("SELECT payload FROM run_snapshots WHERE run_id = ?",
                (rs, row) -> readJson(rs.getString(1), RunSnapshot.class), runId).stream().findFirst().orElse(null);
    }

    private List<RunEvent> loadEvents(String runId) {
        return jdbc.query("""
                        SELECT kind, name, call_id, status, input_text, output_text, truncated,
                               duration_ms, input_tokens, output_tokens, total_tokens, created_at
                        FROM run_events WHERE run_id = ? ORDER BY seq ASC
                        """,
                (rs, row) -> new RunEvent(
                        rs.getString("kind"),
                        rs.getString("name"),
                        rs.getString("call_id"),
                        rs.getString("status"),
                        rs.getString("input_text"),
                        rs.getString("output_text"),
                        rs.getBoolean("truncated"),
                        nullableLong(rs, "duration_ms"),
                        nullableInt(rs, "input_tokens"),
                        nullableInt(rs, "output_tokens"),
                        nullableInt(rs, "total_tokens"),
                        rs.getString("created_at")), runId);
    }

    private boolean exists(String id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(1) FROM runs WHERE id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    private RunSummary mapSummary(ResultSet rs, int rowNum) throws SQLException {
        return new RunSummary(
                rs.getString("id"),
                rs.getString("status"),
                rs.getString("task"),
                rs.getString("created_at"),
                rs.getString("agent_id"),
                rs.getString("agent_name"),
                rs.getString("model"),
                nullableLong(rs, "duration_ms"),
                nullableInt(rs, "input_tokens"),
                nullableInt(rs, "output_tokens"),
                nullableInt(rs, "total_tokens"),
                rs.getString("eval_run_id"),
                rs.getString("owner_id"),
                rs.getBoolean("is_draft"),
                rs.getLong("created_epoch_ms"),
                rs.getString("conversation_id"),
                rs.getString("parent_run_id"),
                rs.getInt("depth"));
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long value = rs.getLong(col);
        return rs.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rs, String col) throws SQLException {
        int value = rs.getInt(col);
        return rs.wasNull() ? null : value;
    }

    private static long parseEpochMs(String iso) {
        if (iso == null || iso.isBlank()) return System.currentTimeMillis();
        try {
            return Instant.parse(iso).toEpochMilli();
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存运行快照", e);
        }
    }

    private <T> T readJson(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取运行快照", e);
        }
    }
}
