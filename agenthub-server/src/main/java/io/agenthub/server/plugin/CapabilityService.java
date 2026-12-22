package io.agenthub.server.plugin;

import io.agenthub.server.credential.SecretVault;
import io.agenthub.server.security.AccessControl;
import io.agenthub.server.security.AccessControl.Actor;
import io.agenthub.server.storage.Catalog;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

@Service
public class CapabilityService {
    private static final String SECRET_PREFIX = "capability:";
    private static final Set<String> BUILTIN_NAMES = Set.of("load_skill_through_path", "read_skill", "reset_tools",
            "todo_write", "deliver_artifact", "enter_plan_mode", "exit_plan_mode", "wait_async_results");

    public static final Catalog.Kind<Capability> CAPABILITIES = new Catalog.Kind<>("capability", Capability.class);

    private final Catalog catalog;
    private final CapabilityConnections connections;
    private final SecretVault secretVault;
    private final BuiltinToolCatalog builtinTools;
    private final ObjectProvider<CapabilityUsage> usage;

    CapabilityService(Catalog catalog, CapabilityConnections connections,
                      SecretVault secretVault, BuiltinToolCatalog builtinTools,
                      ObjectProvider<CapabilityUsage> usage) {
        this.catalog = catalog;
        this.connections = connections;
        this.secretVault = secretVault;
        this.builtinTools = builtinTools;
        this.usage = usage;
    }

    /** 发现某个 MCP 服务暴露的工具；兼容旧 GET 调用。 */
    List<String> discoverMcp(String endpoint, String credentialRef) {
        return discoverMcp(null, endpoint, credentialRef, null, Actor.local());
    }

    /** 发现某个 MCP 服务暴露的工具；优先使用表单临时密钥，其次已保存能力密钥，再其次凭据引用名与部署默认值。 */
    List<String> discoverMcp(String id, String endpoint, String credentialRef, String secret, Actor actor) {
        String explicit = blankToNull(secret);
        if (id != null && !id.isBlank()) {
            var existing = catalog.find(CAPABILITIES, id.strip());
            if (existing.isPresent()) {
                AccessControl.requireReadable(actor, existing.get().ownerId(), existing.get().visibility(),
                        "无权访问该能力的凭据配置");
                if (explicit == null && (credentialRef == null || credentialRef.isBlank())
                        && existing.get().kind() == Kind.MCP
                        && existing.get().mcp() != null && existing.get().mcp().hasSecret()) {
                    explicit = secretVault.get(SECRET_PREFIX + id.strip())
                            .orElseThrow(() -> new IllegalStateException("已保存的 MCP 令牌不存在，请重新编辑该能力并输入令牌"));
                }
            }
        }
        return connections.discoverMcp(endpoint, credentialRef, explicit);
    }

    /** 登记前的连接检查：支持表单临时明文密钥或引用已保存能力的加密密钥，不写入数据库。 */
    public CapabilityConnections.Check check(CapabilityRequest request) {
        return check(request, Actor.local());
    }

    public CapabilityConnections.Check check(CapabilityRequest request, Actor actor) {
        if (request == null || request.kind() == null) throw new IllegalArgumentException("请选择能力类型");
        String rawSecret = blankToNull(request.secret());
        boolean clearSecret = Boolean.TRUE.equals(request.clearSecret());
        Capability probe = request.toCapability();
        if (request.id() != null && !request.id().isBlank()) {
            var existing = catalog.find(CAPABILITIES, request.id().strip());
            if (existing.isPresent()) {
                AccessControl.requireReadable(actor, existing.get().ownerId(), existing.get().visibility(),
                        "无权访问该能力的凭据配置");
                if (rawSecret == null && !clearSecret && existing.get().kind() == request.kind()
                        && hasSecret(existing.get())) {
                    probe = withSecretMeta(probe, true, existingSecretHint(existing.get()));
                }
            }
        }
        if (clearSecret || rawSecret != null) {
            probe = withSecretMeta(probe, false, "");
        }
        return connections.check(probe, rawSecret);
    }

    Capability register(CapabilityRequest request, Actor actor) {
        if (request == null) throw new IllegalArgumentException("请填写能力信息");
        if (request.id() == null || !request.id().matches("[a-z][a-z0-9_]{0,31}")) {
            throw new IllegalArgumentException("能力标识须为小写字母开头的 1 至 32 位字母、数字或下划线");
        }
        if (request.id().startsWith("mcp_") || request.id().startsWith("db_")
                || builtinTools.isReservedPrefix(request.id())
                || BUILTIN_NAMES.contains(request.id())) {
            throw new IllegalArgumentException("能力标识与运行时保留名称冲突");
        }
        String source = request.source() == null || request.source().isBlank() ? "external" : request.source();
        String ownerId = actor.authEnabled() ? actor.userId() : "";
        String visibility = AccessControl.normalizeResourceVisibility(request.visibility(), actor.authEnabled());
        var base = normalize(new Capability(request.id(), request.description(), request.kind(),
                source, request.operation(), request.http(), request.jdbc(), request.mcp(), ownerId, visibility));
        String rawSecret = blankToNull(request.secret());
        Capability normalized;
        if (rawSecret != null) {
            validateSecretTarget(base, rawSecret);
            normalized = withCredential(base, "", true, SecretVault.mask(rawSecret));
            connections.validate(normalized, rawSecret);
            secretVault.put(SECRET_PREFIX + normalized.id(), rawSecret);
        } else {
            normalized = withSecretMeta(base, false, "");
            connections.validate(normalized, null);
        }
        catalog.insert(CAPABILITIES, normalized.id(), normalized);
        return normalized;
    }

    /**
     * 修改已登记的能力。标识、类型、来源和归属人不变；
     * 描述、操作、可见性、连接明细和凭据可以改，改完重新校验并回收旧 JDBC 连接池。
     */
    Capability update(String id, CapabilityRequest incoming, Actor actor) {
        Capability existing = catalog.require(CAPABILITIES, id);
        AccessControl.requireManageable(actor, existing.ownerId(), "无权修改其他用户的能力");
        if (incoming == null || incoming.kind() != existing.kind() || !Objects.equals(incoming.source(), existing.source())) {
            throw new IllegalArgumentException("能力的类型和来源不能修改，请删除后重新登记");
        }
        String nextVisibility = (incoming.visibility() == null || incoming.visibility().isBlank())
                ? existing.visibility()
                : AccessControl.normalizeResourceVisibility(incoming.visibility(), actor.authEnabled());
        if (AccessControl.SHARED.equals(existing.visibility()) && AccessControl.PRIVATE.equals(nextVisibility)) {
            var others = usage.getObject().otherOwnersAgentsUsing(id, existing.ownerId());
            if (!others.isEmpty()) {
                throw new IllegalArgumentException("能力仍被其他用户的智能体「" + String.join("」「", others) + "」引用，无法设为私有");
            }
        }
        var base = normalize(new Capability(existing.id(), incoming.description(), existing.kind(),
                existing.source(), incoming.operation(), incoming.http(), incoming.jdbc(), incoming.mcp(),
                existing.ownerId(), nextVisibility));
        String rawSecret = blankToNull(incoming.secret());
        boolean clearSecret = Boolean.TRUE.equals(incoming.clearSecret());
        String incomingRef = credentialRefOf(base);
        boolean httpAuthNone = base.kind() == Kind.HTTP && base.http() != null
                && (base.http().auth() == null || base.http().auth().isBlank()
                || "none".equals(base.http().auth().toLowerCase(Locale.ROOT)));
        String secretId = SECRET_PREFIX + id;

        Capability normalized;
        boolean writeSecret = false;
        boolean deleteSecret = false;
        if (rawSecret != null) {
            validateSecretTarget(base, rawSecret);
            normalized = withCredential(base, "", true, SecretVault.mask(rawSecret));
            connections.validate(normalized, rawSecret);
            writeSecret = true;
        } else if (clearSecret || !incomingRef.isBlank() || httpAuthNone) {
            normalized = withSecretMeta(base, false, "");
            connections.validate(normalized, null);
            deleteSecret = true;
        } else if (hasSecret(existing)) {
            String existingSecret = secretVault.get(secretId)
                    .orElseThrow(() -> new IllegalStateException("已保存的密钥不存在，请重新编辑该能力并输入密钥"));
            String hint = existingSecretHint(existing);
            if (hint.isBlank()) hint = secretVault.hint(secretId).orElse("");
            normalized = withCredential(base, "", true, hint);
            connections.validate(normalized, existingSecret);
        } else {
            normalized = withSecretMeta(base, false, "");
            connections.validate(normalized, null);
        }

        if (writeSecret) {
            secretVault.put(secretId, rawSecret);
        } else if (deleteSecret) {
            secretVault.delete(secretId);
        }
        catalog.update(CAPABILITIES, id, normalized);
        connections.evict(id);
        return normalized;
    }

    /** 删除一条能力。仍被智能体引用时拒绝，避免留下悬空授权；删除后清理密文与连接池。 */
    void delete(String id, Actor actor) {
        Capability existing = catalog.require(CAPABILITIES, id);
        AccessControl.requireManageable(actor, existing.ownerId(), "无权删除其他用户的能力");
        // 引用关系由智能体侧回答；用延迟查找，避免能力层与智能体在启动时互相等待。
        var users = usage.getObject().agentsUsing(id);
        if (!users.isEmpty()) {
            throw new IllegalArgumentException("能力仍被智能体「" + String.join("」「", users) + "」引用，请先解除绑定");
        }
        catalog.delete(CAPABILITIES, id);
        secretVault.delete(SECRET_PREFIX + id);
        connections.evict(id);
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
                capability.kind() == Kind.MCP ? capability.mcp() : null,
                capability.ownerId(), capability.visibility());
    }

    private static void validateSecretTarget(Capability capability, String rawSecret) {
        if (rawSecret.length() > 2048) {
            throw new IllegalArgumentException("密钥长度不能超过 2048 个字符");
        }
        if (capability.kind() == Kind.HTTP) {
            if (capability.http() == null) {
                throw new IllegalArgumentException("请先填写 HTTP 服务地址与鉴权方式");
            }
            String auth = capability.http().auth() == null ? "none" : capability.http().auth().toLowerCase(Locale.ROOT);
            if ("none".equals(auth)) {
                throw new IllegalArgumentException("鉴权方式为「无」时不应输入密钥");
            }
        } else if (capability.kind() == Kind.JDBC) {
            if (capability.jdbc() == null || capability.jdbc().url() == null || capability.jdbc().url().isBlank()) {
                throw new IllegalArgumentException("请填写 JDBC URL 后再保存数据库密码");
            }
        }
    }

    private static boolean hasSecret(Capability capability) {
        return switch (capability.kind()) {
            case HTTP -> capability.http() != null && capability.http().hasSecret();
            case JDBC -> capability.jdbc() != null && capability.jdbc().hasSecret();
            case MCP -> capability.mcp() != null && capability.mcp().hasSecret();
        };
    }

    private static String existingSecretHint(Capability capability) {
        return switch (capability.kind()) {
            case HTTP -> capability.http() == null ? "" : capability.http().secretHint();
            case JDBC -> capability.jdbc() == null ? "" : capability.jdbc().secretHint();
            case MCP -> capability.mcp() == null ? "" : capability.mcp().secretHint();
        };
    }

    private static String credentialRefOf(Capability capability) {
        String ref = switch (capability.kind()) {
            case HTTP -> capability.http() == null ? "" : capability.http().credentialRef();
            case JDBC -> capability.jdbc() == null ? "" : capability.jdbc().credentialRef();
            case MCP -> capability.mcp() == null ? "" : capability.mcp().credentialRef();
        };
        return ref == null ? "" : ref.strip();
    }

    private static Capability withSecretMeta(Capability capability, boolean hasSecret, String secretHint) {
        return withCredential(capability, null, hasSecret, secretHint);
    }

    private static Capability withCredential(Capability capability, String credentialRefOverride,
                                             boolean hasSecret, String secretHint) {
        String hint = secretHint == null ? "" : secretHint;
        return switch (capability.kind()) {
            case HTTP -> {
                HttpDetail d = capability.http();
                HttpDetail next = d == null ? null : new HttpDetail(d.method(), d.baseUrl(), d.auth(),
                        credentialRefOverride != null ? credentialRefOverride : d.credentialRef(),
                        d.headers(), d.bodyTemplate(), d.pick(), hasSecret, hint);
                yield new Capability(capability.id(), capability.description(), capability.kind(),
                        capability.source(), capability.operation(), next, null, null,
                        capability.ownerId(), capability.visibility());
            }
            case JDBC -> {
                JdbcDetail d = capability.jdbc();
                JdbcDetail next = d == null ? null : new JdbcDetail(d.url(), d.username(),
                        credentialRefOverride != null ? credentialRefOverride : d.credentialRef(),
                        d.sql(), d.paramTypes(), hasSecret, hint);
                yield new Capability(capability.id(), capability.description(), capability.kind(),
                        capability.source(), capability.operation(), null, next, null,
                        capability.ownerId(), capability.visibility());
            }
            case MCP -> {
                McpDetail d = capability.mcp();
                McpDetail next = d == null
                        ? (hasSecret ? new McpDetail("", credentialRefOverride != null ? credentialRefOverride : "", true, hint) : null)
                        : new McpDetail(d.endpoint(),
                                credentialRefOverride != null ? credentialRefOverride : d.credentialRef(),
                                hasSecret, hint);
                yield new Capability(capability.id(), capability.description(), capability.kind(),
                        capability.source(), capability.operation(), null, null, next,
                        capability.ownerId(), capability.visibility());
            }
        };
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    public List<Capability> list() {
        return catalog.list(CAPABILITIES);
    }

    public List<Capability> listFor(Actor actor) {
        return list().stream()
                .filter(cap -> AccessControl.canReadResource(actor, cap.ownerId(), cap.visibility()))
                .toList();
    }

    public Capability requireReadable(String id, Actor actor) {
        Capability capability = require(id);
        AccessControl.requireReadable(actor, capability.ownerId(), capability.visibility(), "无权访问其他用户的能力");
        return capability;
    }

    /** 模型在技能草稿里可以引用的工具名；数据源展开为它自带的基础工具和自定义 SQL，并包含平台内置基础工具。 */
    public List<String> toolNames() {
        return toolNamesOf(list());
    }

    public List<String> toolNamesFor(Actor actor) {
        return toolNamesOf(listFor(actor));
    }

    private List<String> toolNamesOf(List<Capability> capabilities) {
        var names = new ArrayList<String>();
        for (Capability capability : capabilities) {
            if (connections.isDataSource(capability)) {
                names.addAll(connections.dataSourceToolNames());
                if (connections.hasCustomQuery(capability)) names.add(capability.id());
            } else names.add(CapabilityConnections.toolName(capability));
        }
        names.addAll(builtinTools.allToolNames());
        return names.stream().distinct().toList();
    }

    public boolean isDataSource(Capability capability) {
        return connections.isDataSource(capability);
    }

    /** 技能查询名不能撞上 Harness 内置工具、数据源工具或平台内置基础工具的保留前缀。 */
    public boolean isReservedToolName(String name) {
        return BUILTIN_NAMES.contains(name) || name.startsWith("db_") || name.startsWith("mcp_")
                || builtinTools.isReservedPrefix(name);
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
     * 凭据支持 {@link SecretVault} 加密保存（仅暴露 {@code hasSecret}/{@code secretHint}）或环境变量引用名。
     */
    public record Capability(String id, String description, Kind kind, String source, String operation,
                             HttpDetail http, JdbcDetail jdbc, McpDetail mcp,
                             String ownerId, String visibility) {
        public Capability {
            ownerId = AccessControl.defaultStoredOwner(ownerId);
            visibility = AccessControl.defaultStoredVisibility(visibility);
        }

        public Capability(String id, String description, Kind kind, String source, String operation,
                          HttpDetail http, JdbcDetail jdbc, McpDetail mcp) {
            this(id, description, kind, source, operation, http, jdbc, mcp, "", AccessControl.SHARED);
        }

        /** 沿用部署默认连接的简单能力，供预置数据和旧格式使用。 */
        public static Capability plain(String id, String description, Kind kind, String source, String operation) {
            return new Capability(id, description, kind, source, operation, null, null, null, "", AccessControl.SHARED);
        }
    }

    /** 登记、修改与连接检查的请求体；{@code secret} 仅在提交时加密写入 {@link SecretVault}。 */
    public record CapabilityRequest(String id, String description, Kind kind, String source, String operation,
                                    HttpDetail http, JdbcDetail jdbc, McpDetail mcp,
                                    String secret, Boolean clearSecret, String visibility) {
        Capability toCapability() {
            return new Capability(id, description, kind, source, operation, http, jdbc, mcp, "", visibility);
        }
    }

    /** HTTP 接口的请求细节。{@code auth} 取 none / bearer / apikey。 */
    public record HttpDetail(String method, String baseUrl, String auth, String credentialRef,
                             Map<String, String> headers, String bodyTemplate, String pick,
                             boolean hasSecret, String secretHint) {
        public HttpDetail {
            headers = headers == null ? Map.of() : headers;
            secretHint = secretHint == null ? "" : secretHint;
        }

        public HttpDetail(String method, String baseUrl, String auth, String credentialRef,
                          Map<String, String> headers, String bodyTemplate, String pick) {
            this(method, baseUrl, auth, credentialRef, headers, bodyTemplate, pick, false, "");
        }
    }

    /**
     * 数据库的连接信息与可选的自定义 SQL（单条只读语句，{@code :param} 命名参数）。
     * {@code paramTypes} 按参数名声明 JDBC 类型（text / integer / number / date），未声明的按文本绑定。
     */
    public record JdbcDetail(String url, String username, String credentialRef, String sql,
                             Map<String, String> paramTypes, boolean hasSecret, String secretHint) {
        public JdbcDetail {
            paramTypes = paramTypes == null ? Map.of() : paramTypes;
            secretHint = secretHint == null ? "" : secretHint;
        }

        public JdbcDetail(String url, String username, String credentialRef, String sql,
                          Map<String, String> paramTypes) {
            this(url, username, credentialRef, sql, paramTypes, false, "");
        }
    }

    /** MCP 服务的地址；传输固定为 Streamable HTTP。 */
    public record McpDetail(String endpoint, String credentialRef, boolean hasSecret, String secretHint) {
        public McpDetail {
            secretHint = secretHint == null ? "" : secretHint;
        }

        public McpDetail(String endpoint, String credentialRef) {
            this(endpoint, credentialRef, false, "");
        }
    }
}
