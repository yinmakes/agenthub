package io.agenthub.server.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class Catalog {
    public record Kind<T>(String name, Class<T> type) {}

    public static final class MissingRecord extends RuntimeException {
        private MissingRecord() {
            super("资源不存在");
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    Catalog(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private <T> Optional<T> find(Kind<T> kind, String id) {
        return jdbc.query("SELECT payload FROM catalog WHERE kind = ? AND id = ?",
                (rs, row) -> read(rs.getString(1), kind.type()), kind.name(), id).stream().findFirst();
    }

    public <T> List<T> list(Kind<T> kind) {
        return jdbc.query("SELECT payload FROM catalog WHERE kind = ? ORDER BY modified_at DESC, id",
                (rs, row) -> read(rs.getString(1), kind.type()), kind.name());
    }

    public <T> List<T> recent(Kind<T> kind) {
        return jdbc.query("SELECT payload FROM catalog WHERE kind = ? ORDER BY modified_at DESC LIMIT 25",
                (rs, row) -> read(rs.getString(1), kind.type()), kind.name());
    }

    public <T> void insert(Kind<T> kind, String id, T value) {
        jdbc.update("INSERT INTO catalog (kind, id, payload, modified_at) VALUES (?, ?, ?, ?)",
                kind.name(), id, write(value), System.currentTimeMillis());
    }

    public <T> void update(Kind<T> kind, String id, T value) {
        int affected = jdbc.update("UPDATE catalog SET payload = ?, modified_at = ? WHERE kind = ? AND id = ?",
                write(value), System.currentTimeMillis(), kind.name(), id);
        if (affected != 1) throw new IllegalStateException("无法更新记录 " + id);
    }

    /** 删除一条记录；记录不存在时按缺失处理，调用方通常先用 {@link #require} 确认。 */
    public <T> void delete(Kind<T> kind, String id) {
        if (jdbc.update("DELETE FROM catalog WHERE kind = ? AND id = ?", kind.name(), id) != 1) throw new MissingRecord();
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存记录", e);
        }
    }

    public <T> T require(Kind<T> kind, String id) {
        if (id == null || id.isBlank() || id.length() > 120) throw new IllegalArgumentException("缺少有效资源标识");
        return find(kind, id).orElseThrow(MissingRecord::new);
    }

    public <T> void seed(Kind<T> kind, String id, T value) {
        if (find(kind, id).isEmpty()) insert(kind, id, value);
    }

    private <T> T read(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取记录", e);
        }
    }
}
