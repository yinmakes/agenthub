package io.agenthub.runtime.tool.jdbc;

import io.agenthub.runtime.source.QuerySource;
import io.agenthub.runtime.tool.Parameter;
import io.agenthub.runtime.tool.ReadOnlyTool;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.query.QueryResults;
import java.util.List;
import java.util.Map;

/**
 * 兼容旧版"单参数 SQL 模板"能力的 JDBC 工具。新技能请把查询写进技能包，
 * 由 {@link io.agenthub.runtime.tool.query.QueryTools#skillQuery} 生成工具。
 */
public final class JdbcTool {
    private JdbcTool() {}

    public static ToolBinding binding(String name, String description, Parameter parameter, QuerySource source, String sql) {
        return ReadOnlyTool.binding(name, description, List.of(parameter), input -> {
            Object value = input.get(parameter.name());
            return QueryResults.json(source.query(sql, Map.of(parameter.name(), value)));
        });
    }
}
