package io.agenthub.runtime.tool.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Array;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 把 JDBC 结果转成给模型阅读的 JSON：时间转为 ISO 文本，数值保持数值，超长结果截断。
 */
public final class QueryResults {
    static final int MAX_CHARS = 32000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private QueryResults() {}

    public static String json(List<Map<String, Object>> rows) {
        return json((Object) rows, MAX_CHARS);
    }

    public static String json(Object value, int maxChars) {
        try {
            String text = JSON.writeValueAsString(normalize(value));
            if (text.length() <= maxChars) return text;
            return text.substring(0, maxChars) + "…（结果已截断，请缩小查询范围）";
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("查询结果无法序列化", e);
        }
    }

    private static Object normalize(Object value) {
        if (value == null) return null;
        if (value instanceof Map<?, ?> map) {
            var copy = new java.util.LinkedHashMap<String, Object>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), normalize(item)));
            return copy;
        }
        if (value instanceof Iterable<?> items) {
            var copy = new ArrayList<Object>();
            items.forEach(item -> copy.add(normalize(item)));
            return copy;
        }
        if (value instanceof Timestamp timestamp) return timestamp.toInstant().toString();
        if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
        if (value instanceof java.util.Date date) return date.toInstant().toString();
        if (value instanceof Array array) {
            try {
                return normalize(List.of((Object[]) array.getArray()));
            } catch (java.sql.SQLException e) {
                return array.toString();
            }
        }
        if (value instanceof LocalDate || value instanceof Number || value instanceof Boolean || value instanceof String) {
            return value instanceof BigDecimal decimal && decimal.scale() > 6 ? decimal.setScale(6, RoundingMode.HALF_UP) : value;
        }
        return value.toString();
    }
}
