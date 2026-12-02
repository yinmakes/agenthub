package io.agenthub.runtime.skill.query;

import java.util.List;

/**
 * 技能包里的一个查询定义：一段只读 SQL 及其参数契约。发布后不可变，运行时对应一个工具。
 *
 * @param name        工具名，须在全量工具中唯一
 * @param description 给模型看的用途说明
 * @param sql         带 {@code :param} 命名参数的单条 SELECT / WITH 语句
 * @param params      参数契约，顺序即模型看到的顺序
 */
public record QueryDefinition(String name, String description, String sql, List<QueryParam> params) {
    public QueryDefinition {
        if (name == null || !name.matches("[a-z][a-z0-9_]{0,31}")) {
            throw new IllegalArgumentException("查询名须为小写字母开头的字母、数字或下划线，最多 32 字符");
        }
        if (name.startsWith("db_")) throw new IllegalArgumentException("查询名 " + name + " 使用了数据源工具保留前缀 db_");
        if (description == null || description.isBlank() || description.length() > 500) {
            throw new IllegalArgumentException("查询 " + name + " 需要 1 至 500 字符的说明");
        }
        if (sql == null || sql.isBlank() || sql.length() > 16384) {
            throw new IllegalArgumentException("查询 " + name + " 的 SQL 须为 1 至 16384 字符");
        }
        params = params == null ? List.of() : List.copyOf(params);
    }

    /** 按 {@link #params} 的顺序把模型输入转换成 JDBC 命名参数。 */
    public java.util.Map<String, Object> bind(java.util.Map<String, Object> input) {
        var bound = new java.util.LinkedHashMap<String, Object>();
        for (QueryParam param : params) {
            Object value = input == null ? null : input.get(param.name());
            if (!(value instanceof String text)) throw new IllegalArgumentException("缺少参数 " + param.name());
            bound.put(param.name(), param.convert(text));
        }
        return bound;
    }
}
