package io.agenthub.runtime.skill.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 读取技能包 {@code queries/queries.yaml} 中的查询清单，并校验其与 {@code queries/*.sql} 一致。
 * 清单格式：
 * <pre>
 * queries:
 *   report_by_name:
 *     description: 按报表名称模糊查询
 *     sql: report_by_name.sql          # 可省略，默认与查询同名
 *     params:
 *       keyword:
 *         description: 报表名称关键字
 *         pattern: "[\p{L}\p{N}_-]{1,64}"
 *         type: text                   # text | integer | number | date
 * </pre>
 */
public final class QueryManifest {
    public static final String FILE = "queries/queries.yaml";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final int MAX_QUERIES = 32;
    private static final Map<QueryParam.Type, Pattern> DEFAULT_PATTERN = Map.of(
            QueryParam.Type.TEXT, Pattern.compile("[^\\p{Cntrl}]{1,200}"),
            QueryParam.Type.INTEGER, Pattern.compile("-?\\d{1,18}"),
            QueryParam.Type.NUMBER, Pattern.compile("-?\\d{1,18}(?:\\.\\d{1,6})?"),
            QueryParam.Type.DATE, Pattern.compile("\\d{4}-\\d{2}-\\d{2}"));

    private QueryManifest() {}

    /** 没有清单时返回空列表；有清单则必须完整合法。 */
    public static List<QueryDefinition> read(Map<String, byte[]> resources) {
        byte[] manifest = resources.get(FILE);
        if (manifest == null) return List.of();
        try {
            JsonNode root = YAML.readTree(new String(manifest, StandardCharsets.UTF_8));
            JsonNode queries = root == null ? null : root.path("queries");
            if (queries.isMissingNode() || queries.isNull()) return List.of();
            if (!queries.isObject()) throw new IllegalArgumentException(FILE + " 的 queries 须为键值对象");
            if (queries.size() > MAX_QUERIES) throw new IllegalArgumentException("每个技能最多定义 " + MAX_QUERIES + " 个查询");
            var result = new ArrayList<QueryDefinition>();
            for (var entry : queries.properties()) {
                String name = entry.getKey();
                result.add(definition(name, entry.getValue(), resources));
            }
            return List.copyOf(result);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            String detail = e.getMessage() == null ? "" : e.getMessage().replaceAll("(?s).*?(line: \\d+, column: \\d+).*", "$1");
            throw new IllegalArgumentException("无法解析 " + FILE + (detail.isBlank() ? "" : "（" + detail + "）"), e);
        }
    }

    private static QueryDefinition definition(String name, JsonNode node, Map<String, byte[]> resources) {
        if (!node.isObject()) throw new IllegalArgumentException("查询 " + name + " 的定义须为键值对象");
        String description = node.path("description").textValue();
        String file = node.path("sql").textValue();
        if (file == null || file.isBlank()) file = name + ".sql";
        if (!file.matches("[\\p{L}\\p{N}_-]{1,120}\\.sql")) throw new IllegalArgumentException("查询 " + name + " 的 SQL 文件名无效");
        byte[] bytes = resources.get("queries/" + file);
        if (bytes == null) throw new IllegalArgumentException("查询 " + name + " 缺少 queries/" + file);
        String sql = new String(bytes, StandardCharsets.UTF_8);
        SqlGuard.requireReadOnly(sql);
        var params = new ArrayList<QueryParam>();
        JsonNode declared = node.path("params");
        if (declared.isObject()) {
            for (var param : declared.properties()) {
                JsonNode spec = param.getValue();
                String description0 = spec.isTextual() ? spec.textValue() : spec.path("description").textValue();
                QueryParam.Type type = type(name, param.getKey(), spec.path("type").asText("text"));
                String pattern0 = spec.isTextual() ? null : spec.path("pattern").textValue();
                Pattern pattern = pattern0 == null || pattern0.isBlank()
                        ? DEFAULT_PATTERN.get(type) : Pattern.compile(pattern0);
                params.add(new QueryParam(param.getKey(), description0, pattern, type));
            }
        } else if (!declared.isMissingNode() && !declared.isNull()) {
            throw new IllegalArgumentException("查询 " + name + " 的 params 须为键值对象");
        }
        Set<String> declaredNames = new LinkedHashSet<>();
        params.forEach(param -> {
            if (!declaredNames.add(param.name())) throw new IllegalArgumentException("查询 " + name + " 重复声明参数 " + param.name());
        });
        Set<String> used = SqlGuard.parameters(sql);
        if (!used.equals(declaredNames)) {
            throw new IllegalArgumentException("查询 " + name + " 的参数声明与 SQL 中的命名参数不一致：SQL 使用 "
                    + used + "，清单声明 " + declaredNames);
        }
        return new QueryDefinition(name, description, sql, params);
    }

    private static QueryParam.Type type(String query, String param, String text) {
        try {
            return QueryParam.Type.valueOf(text == null ? "TEXT" : text.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("查询 " + query + " 的参数 " + param + " 类型无效：" + text);
        }
    }
}
