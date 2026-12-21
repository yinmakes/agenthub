package io.agenthub.server.plugin;

import io.agenthub.runtime.source.QuerySource;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.query.QueryTools;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService.Kind;
import io.agenthub.server.plugin.connections.HttpConnections;
import io.agenthub.server.plugin.connections.JdbcConnections;
import io.agenthub.server.plugin.connections.McpConnections;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 能力单元的统一入口：按类型分发到对应的连接类，并回答"这个能力是什么、能不能用"。
 * 本类不持有连接细节；新增一种能力单元时，在这里加一个分支，并在 {@code connections} 下加一个类。
 */
@Service
public class CapabilityConnections {
    private final HttpConnections http;
    private final JdbcConnections jdbc;
    private final McpConnections mcp;

    CapabilityConnections(HttpConnections http, JdbcConnections jdbc, McpConnections mcp) {
        this.http = http;
        this.jdbc = jdbc;
        this.mcp = mcp;
    }

    /** 登记前的校验：来源可用、操作有效；MCP 还要确认工具真实存在。 */
    void validate(Capability capability, String explicitSecret) {
        switch (capability.kind()) {
            case HTTP -> http.binding(capability, explicitSecret);
            case JDBC -> jdbc.validate(capability, explicitSecret);
            case MCP -> {
                if (!"external".equals(capability.source())) throw new IllegalArgumentException("无效的 MCP 来源");
                McpConnections.toolName(capability.id(), capability.operation());
                mcp.validate(capability, explicitSecret);
            }
        }
    }

    /** 页面"测试连接"：校验配置并实际连一次，返回说明文字。 */
    Check check(Capability capability, String explicitSecret) {
        Capability probe = new Capability(capability.id() == null ? "check" : capability.id(),
                capability.description() == null || capability.description().isBlank() ? "连接检查" : capability.description(),
                capability.kind(), capability.source() == null ? "external" : capability.source(),
                capability.operation() == null ? "" : capability.operation(),
                capability.http(), capability.jdbc(), capability.mcp());
        return switch (capability.kind()) {
            case HTTP -> http.check(probe, explicitSecret);
            case JDBC -> jdbc.check(probe, explicitSecret);
            case MCP -> {
                if (probe.operation() == null || probe.operation().isBlank()) yield mcp.check(probe, explicitSecret);
                mcp.validate(probe, explicitSecret);
                yield Check.ok("连接成功，工具 " + probe.operation() + " 可用。");
            }
        };
    }

    /** 回收指定能力关联的动态连接池（更新或删除时调用）。 */
    public void evict(String capabilityId) {
        jdbc.evict(capabilityId);
    }

    /**
     * 测试连接的结果。{@code warning} 为 true 表示"能连上"但不能据此认为配置可用，
     * 例如服务地址对探活请求返回了错误状态码。
     */
    public record Check(String message, boolean warning) {
        public static Check ok(String message) { return new Check(message, false); }
    }

    /** 数据源能力没有固定工具：它的工具由技能包在运行时派生，自带 SQL 时另有一个。 */
    public boolean isDataSource(Capability capability) {
        return jdbc.isDataSource(capability);
    }

    /** 数据源能力是否自带 SQL 工具。 */
    public boolean hasCustomQuery(Capability capability) {
        return jdbc.hasCustomQuery(capability);
    }

    public boolean adhocQuery() {
        return jdbc.adhoc();
    }

    public List<String> discoverMcp(String endpoint, String credentialRef, String explicitSecret) {
        return mcp.discover(endpoint, credentialRef, explicitSecret);
    }

    /** 数据源能力 → 已配置的连接；未配置时给出明确错误。 */
    QuerySource dataSource(Capability capability) {
        return jdbc.source(capability);
    }

    /** 非数据源能力或自带 SQL 的数据源能力的工具绑定。 */
    ToolBinding binding(Capability capability) {
        return switch (capability.kind()) {
            case HTTP -> http.binding(capability);
            case JDBC -> jdbc.binding(capability);
            case MCP -> mcp.binding(capability);
        };
    }

    /** 数据源自带的基础工具名，供草稿生成和工具名唯一性校验引用。 */
    public List<String> dataSourceToolNames() {
        var names = new ArrayList<String>(List.of(QueryTools.LIST_TABLES, QueryTools.DESCRIBE_TABLE));
        if (jdbc.adhoc()) names.add(QueryTools.QUERY);
        return names;
    }

    public static String toolName(Capability capability) {
        return capability.kind() == Kind.MCP
                ? McpConnections.toolName(capability.id(), capability.operation()) : capability.id();
    }

    public Map<String, Boolean> configuredSources() {
        return Map.of("http", http.configured(), "jdbc", jdbc.externalConfigured(), "mcp", mcp.configured());
    }
}
