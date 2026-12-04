package io.agenthub.server.plugin.connections;

import io.agenthub.runtime.skill.query.QueryDefinition;
import io.agenthub.runtime.skill.query.QueryParam;
import io.agenthub.runtime.skill.query.SqlGuard;
import io.agenthub.runtime.source.JdbcQuerySource;
import io.agenthub.runtime.source.QuerySource;
import io.agenthub.runtime.tool.Parameter;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.jdbc.JdbcTool;
import io.agenthub.runtime.tool.query.QueryTools;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.plugin.CapabilityConnections;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService.JdbcDetail;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

/**
 * 数据源能力单元：一个可查询的库。演示数据源随服务启动创建；外部数据源既可以来自部署配置，
 * 也可以由能力自带的连接信息描述（{@link JdbcDetail}，密码只记引用名）。
 * 技能包里的查询在运行时绑定到 Agent 授权的数据源；能力自带的 SQL 同样变成一个工具。
 * 旧版单参数模板 {@code production-by-station} 仍按原方式装配，待演示数据迁移后移除。
 */
@Component
public class JdbcConnections {
    public static final String DATASOURCE = "datasource";
    static final String LEGACY_TEMPLATE = "production-by-station";
    private static final String DEMO_SQL =
            "SELECT station, production_tons FROM production WHERE station = :station ORDER BY station";
    private static final String DEMO_URL = "jdbc:h2:mem:production-demo;DB_CLOSE_DELAY=-1";
    private static final Pattern PARAM = Pattern.compile("(?s)[^\\u0000]{1,500}");

    private final QuerySource demo;
    private final QuerySource external;
    private final String legacySql;
    private final boolean adhoc;
    private final RuntimeCredentials credentials;

    JdbcConnections(RuntimeCredentials credentials,
                    @Value("${agenthub.query.url}") String url,
                    @Value("${agenthub.query.sql}") String legacySql,
                    @Value("${agenthub.query.adhoc:false}") boolean adhoc) {
        this.demo = JdbcQuerySource.embedded(DEMO_URL, "sa", "");
        var seed = new JdbcTemplate(new DriverManagerDataSource(DEMO_URL, "sa", ""));
        seed.execute("CREATE TABLE IF NOT EXISTS production (station VARCHAR(32) PRIMARY KEY, production_tons DECIMAL(10,2))");
        seed.update("MERGE INTO production (station, production_tons) KEY(station) VALUES ('ST-001', 128.50), ('ST-002', 95.75)");
        this.external = url.isBlank() ? null : JdbcQuerySource.external(url, credentials.jdbcUser(), credentials.jdbcPassword());
        this.legacySql = legacySql == null ? "" : legacySql;
        this.adhoc = adhoc;
        this.credentials = credentials;
    }

    public boolean externalConfigured() {
        return external != null;
    }

    public boolean adhoc() {
        return adhoc;
    }

    public boolean isDataSource(Capability capability) {
        return capability.kind() == CapabilityService.Kind.JDBC && DATASOURCE.equals(capability.operation());
    }

    public boolean isLegacyTemplate(Capability capability) {
        return capability.kind() == CapabilityService.Kind.JDBC && LEGACY_TEMPLATE.equals(capability.operation());
    }

    /** 数据源能力是否自带 SQL；有则运行时多出一个以能力标识命名的工具。 */
    public boolean hasCustomQuery(Capability capability) {
        return isDataSource(capability) && capability.jdbc() != null
                && capability.jdbc().sql() != null && !capability.jdbc().sql().isBlank();
    }

    /** 校验能力引用的数据源或模板可用：连接信息合规、凭据可解析、SQL 只读。 */
    public void validate(Capability capability) {
        if (isDataSource(capability)) {
            source(capability);
            if (hasCustomQuery(capability)) queryDefinition(capability);
        } else if (isLegacyTemplate(capability)) {
            binding(capability);
        } else {
            throw new IllegalArgumentException("JDBC 能力的操作须为 " + DATASOURCE + "（数据源）");
        }
    }

    /** 登记前的检查：真实连一次库并读取产品信息；有自定义 SQL 时一并校验参数。 */
    public CapabilityConnections.Check check(Capability capability) {
        if (!isDataSource(capability) && !isLegacyTemplate(capability)) {
            throw new IllegalArgumentException("JDBC 能力的操作须为 " + DATASOURCE + "（数据源）");
        }
        String message = "连接成功：" + source(capability).describe();
        if (hasCustomQuery(capability)) {
            var params = queryDefinition(capability).params().stream().map(QueryParam::name).toList();
            message += "。自定义 SQL 只读校验通过" + (params.isEmpty() ? "" : "，参数：" + String.join("、", params));
        }
        return CapabilityConnections.Check.ok(message + "。");
    }

    /** 已授权的数据源能力 → 数据源。草稿试跑只会收到演示来源。 */
    public QuerySource source(Capability capability) {
        if ("demo".equals(capability.source())) return demo;
        if (!"external".equals(capability.source())) throw new IllegalArgumentException("无效的数据库来源");
        JdbcDetail detail = capability.jdbc();
        if (detail != null && detail.url() != null && !detail.url().isBlank()) {
            String url = detail.url().strip();
            if (!url.startsWith("jdbc:") || url.matches("(?i).*password=.*")) {
                throw new IllegalArgumentException("JDBC 地址须以 jdbc: 开头，且不能内嵌密码；密码请用凭据引用名");
            }
            if (detail.username() == null || detail.username().isBlank()) throw new IllegalArgumentException("请填写数据库用户名，建议使用只读账号");
            return JdbcQuerySource.external(url, detail.username().strip(), credentials.resolve(detail.credentialRef(), "数据库"));
        }
        if (external != null) return external;
        throw new IllegalArgumentException("请填写数据库连接信息，或配置部署默认数据源（AGENTHUB_QUERY_JDBC_URL）");
    }

    /** 数据源自带 SQL 的查询契约：登记与装配时先过只读词法校验，参数从 {@code :param} 中识别，按声明的类型转换。 */
    public QueryDefinition queryDefinition(Capability capability) {
        String sql = capability.jdbc().sql();
        SqlGuard.requireReadOnly(sql);
        var params = SqlGuard.parameters(sql).stream().map(name -> new QueryParam(name, "SQL 参数 " + name, PARAM,
                paramType(capability.jdbc().paramTypes(), name))).toList();
        return new QueryDefinition(capability.id(), capability.description(), sql, params);
    }

    private static QueryParam.Type paramType(Map<String, String> declared, String name) {
        String type = declared == null ? null : declared.get(name);
        if (type == null || type.isBlank()) return QueryParam.Type.TEXT;
        try {
            return QueryParam.Type.valueOf(type.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("参数 " + name + " 的类型无效：" + type + "，可选 text、integer、number、date");
        }
    }

    public ToolBinding binding(Capability capability) {
        if (hasCustomQuery(capability)) return QueryTools.skillQuery(queryDefinition(capability), source(capability));
        String sql = "demo".equals(capability.source()) ? DEMO_SQL : legacySql;
        if (sql.isBlank()) throw new IllegalArgumentException("请先配置外部数据源和查询模板");
        return JdbcTool.binding(capability.id(), capability.description(), Parameters.STATION,
                source(capability), sql);
    }
}
