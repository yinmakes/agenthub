package io.agenthub.runtime.tool.query;

import io.agenthub.runtime.skill.query.QueryDefinition;
import io.agenthub.runtime.source.QuerySource;
import io.agenthub.runtime.tool.Parameter;
import io.agenthub.runtime.tool.ReadOnlyTool;
import io.agenthub.runtime.tool.ToolBinding;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 数据源相关工具的装配点：技能包里的每个 {@link QueryDefinition} 一个工具，
 * 外加数据源自带的元数据工具；{@code db_query} 受控自由查询仅在能力层显式开启时提供。
 */
public final class QueryTools {
    public static final String LIST_TABLES = "db_list_tables";
    public static final String DESCRIBE_TABLE = "db_describe_table";
    public static final String QUERY = "db_query";
    private static final Parameter TABLE = new Parameter("table", "表名，可写 schema.table",
            Pattern.compile("[A-Za-z0-9_]{1,64}(?:\\.[A-Za-z0-9_]{1,64})?"), "表名无效");
    private static final Parameter SQL = new Parameter("sql", "单条只读 SELECT 语句，不能带分号",
            Pattern.compile("(?s)[^\\u0000]{1,4000}"), "SQL 无效");
    private static final Function<Exception, String> FAILED = e -> "查询失败：" + e.getMessage();

    private QueryTools() {}

    /** 技能查询 → 工具。参数按技能清单校验并转成 JDBC 类型。 */
    public static ToolBinding skillQuery(QueryDefinition definition, QuerySource source) {
        List<Parameter> parameters = definition.params().stream()
                .map(param -> new Parameter(param.name(), param.description(), param.allowedValues(),
                        "参数 " + param.name() + " 无效")).toList();
        return ReadOnlyTool.binding(definition.name(), definition.description(), parameters,
                input -> QueryResults.json(source.query(definition.sql(), definition.bind(input))), FAILED);
    }

    /** 数据源自带的工具。{@code adhoc} 为 true 时附带有只读兜底的自由查询。 */
    public static List<ToolBinding> baseTools(QuerySource source, boolean adhoc) {
        var tools = new ArrayList<ToolBinding>();
        tools.add(ReadOnlyTool.binding(LIST_TABLES, "列出当前数据源可用的业务表（schema、名称、类型）",
                List.of(), input -> QueryResults.json(source.tables()), FAILED));
        tools.add(ReadOnlyTool.binding(DESCRIBE_TABLE, "查看某张表的列名、类型和是否可空",
                List.of(TABLE), input -> QueryResults.json(source.columns((String) input.get("table"))), FAILED));
        if (adhoc) {
            tools.add(ReadOnlyTool.binding(QUERY, "执行单条只读 SQL（最多 30 行、5 秒超时），仅在技能没有定义所需查询时使用",
                    List.of(SQL), input -> QueryResults.json(source.query((String) input.get("sql"), Map.of())), FAILED));
        }
        return tools;
    }
}
