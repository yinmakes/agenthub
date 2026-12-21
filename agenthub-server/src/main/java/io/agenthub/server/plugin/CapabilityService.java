package io.agenthub.server.plugin;

import io.agenthub.server.storage.Catalog;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

@Service
public class CapabilityService {
    private static final Set<String> BUILTIN_NAMES = Set.of("load_skill_through_path", "read_skill", "reset_tools",
            "todo_write", "deliver_artifact", "enter_plan_mode", "exit_plan_mode", "wait_async_results");

    public static final Catalog.Kind<Capability> CAPABILITIES = new Catalog.Kind<>("capability", Capability.class);

    private final Catalog catalog;
    private final CapabilityConnections connections;
    private final ObjectProvider<CapabilityUsage> usage;

    CapabilityService(Catalog catalog, CapabilityConnections connections, ObjectProvider<CapabilityUsage> usage) {
        this.catalog = catalog;
        this.connections = connections;
        this.usage = usage;
    }

    /** 发现某个 MCP 服务暴露的工具；地址和令牌引用为空时使用部署默认服务。 */
    List<String> discoverMcp(String endpoint, String credentialRef) {
        return connections.discoverMcp(endpoint, credentialRef);
    }

    /** 登记前的连接检查：校验配置并实际连一次，返回给页面显示的说明。 */
    public CapabilityConnections.Check check(Capability capability) {
        if (capability.kind() == null) throw new IllegalArgumentException("请选择能力类型");
        return connections.check(capability);
    }

    Capability register(Capability capability) {
        if (capability.id() == null || !capability.id().matches("[a-z][a-z0-9_]{0,31}")) {
            throw new IllegalArgumentException("能力标识须为小写字母开头的 1 至 32 位字母、数字或下划线");
        }
        if (capability.id().startsWith("mcp_") || capability.id().startsWith("db_")
                || BUILTIN_NAMES.contains(capability.id())) {
            throw new IllegalArgumentException("能力标识与运行时保留名称冲突");
        }
        String source = capability.source() == null || capability.source().isBlank() ? "external" : capability.source();
        var normalized = normalize(new Capability(capability.id(), capability.description(), capability.kind(),
                source, capability.operation(), capability.http(), capability.jdbc(), capability.mcp()));
        connections.validate(normalized);
        catalog.insert(CAPABILITIES, normalized.id(), normalized);
        return normalized;
    }

    /**
     * 修改已登记的能力。标识、类型和来源是能力的身份，登记后不再改变；
     * 描述、操作和连接明细可以改，改完重新校验一次连接。
     */
    Capability update(String id, Capability incoming) {
        Capability existing = catalog.require(CAPABILITIES, id);
        if (incoming.kind() != existing.kind() || !java.util.Objects.equals(incoming.source(), existing.source())) {
            throw new IllegalArgumentException("能力的类型和来源不能修改，请删除后重新登记");
        }
        var normalized = normalize(new Capability(existing.id(), incoming.description(), existing.kind(),
                existing.source(), incoming.operation(), incoming.http(), incoming.jdbc(), incoming.mcp()));
        connections.validate(normalized);
        catalog.update(CAPABILITIES, id, normalized);
        return normalized;
    }

    /** 删除一条能力。仍被智能体引用时拒绝，避免留下悬空授权。 */
    void delete(String id) {
        catalog.require(CAPABILITIES, id);
        // 引用关系由智能体侧回答；用延迟查找，避免能力层与智能体在启动时互相等待。
        var users = usage.getObject().agentsUsing(id);
        if (!users.isEmpty()) {
            throw new IllegalArgumentException("能力仍被智能体「" + String.join("」「", users) + "」引用，请先解除绑定");
        }
        catalog.delete(CAPABILITIES, id);
    }

    /** 校验通用字段，并只保留与类型对应的连接明细，避免一条能力携带别类的配置。 */
    private static Capability normalize(Capability capability) {
        if (capability.description() == null || capability.description().isBlank()
                || capability.description().length() > 300 || capability.kind() == null
                || capability.source() == null || capability.operation() == null
                || capability.operation().length() > 1000) {
            throw new IllegalArgumentException("请填写有效的能力描述、类型、来源和操作");
        }
        return new Capability(capability.id(), capability.description(), capability.kind(), capability.source(),
                capability.operation(), capability.kind() == Kind.HTTP ? capability.http() : null,
                capability.kind() == Kind.JDBC ? capability.jdbc() : null,
                capability.kind() == Kind.MCP ? capability.mcp() : null);
    }

    public List<Capability> list() {
        return catalog.list(CAPABILITIES);
    }

    /** 模型在技能草稿里可以引用的工具名；数据源展开为它自带的基础工具和自定义 SQL。 */
    public List<String> toolNames() {
        var names = new ArrayList<String>();
        for (Capability capability : list()) {
            if (connections.isDataSource(capability)) {
                names.addAll(connections.dataSourceToolNames());
                if (connections.hasCustomQuery(capability)) names.add(capability.id());
            } else names.add(CapabilityConnections.toolName(capability));
        }
        return names.stream().distinct().toList();
    }

    public boolean isDataSource(Capability capability) {
        return connections.isDataSource(capability);
    }

    /** 技能查询名不能撞上 Harness 内置工具或数据源工具的保留前缀。 */
    public boolean isReservedToolName(String name) {
        return BUILTIN_NAMES.contains(name) || name.startsWith("db_") || name.startsWith("mcp_");
    }

    public Capability require(String id) {
        return catalog.require(CAPABILITIES, id);
    }

    public Map<String, Boolean> configuredSources() {
        return connections.configuredSources();
    }

    public enum Kind { HTTP, JDBC, MCP }

    /**
     * 一条已登记的能力。{@code operation} 说明"调什么"：HTTP 是请求路径，JDBC 固定为 {@code datasource}，
     * MCP 是工具名；三类 {@code xxx} 明细说明"怎么连"，缺省时沿用部署默认连接（旧记录没有这些字段）。
     * 明细里只出现凭据的引用名，实际凭据留在部署配置。
     */
    public record Capability(String id, String description, Kind kind, String source, String operation,
                             HttpDetail http, JdbcDetail jdbc, McpDetail mcp) {

        /** 沿用部署默认连接的简单能力，供预置数据和旧格式使用。 */
        public static Capability plain(String id, String description, Kind kind, String source, String operation) {
            return new Capability(id, description, kind, source, operation, null, null, null);
        }
    }

    /** HTTP 接口的请求细节。{@code auth} 取 none / bearer / apikey。 */
    public record HttpDetail(String method, String baseUrl, String auth, String credentialRef,
                             Map<String, String> headers, String bodyTemplate, String pick) {
        public HttpDetail {
            headers = headers == null ? Map.of() : headers;
        }
    }

    /**
     * 数据库的连接信息与可选的自定义 SQL（单条只读语句，{@code :param} 命名参数）。
     * {@code paramTypes} 按参数名声明 JDBC 类型（text / integer / number / date），未声明的按文本绑定。
     */
    public record JdbcDetail(String url, String username, String credentialRef, String sql, Map<String, String> paramTypes) {
        public JdbcDetail {
            paramTypes = paramTypes == null ? Map.of() : paramTypes;
        }
    }

    /** MCP 服务的地址；传输固定为 Streamable HTTP。 */
    public record McpDetail(String endpoint, String credentialRef) {}
}
