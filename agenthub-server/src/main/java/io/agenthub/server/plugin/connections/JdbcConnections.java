package io.agenthub.server.plugin.connections;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.agenthub.runtime.skill.query.QueryDefinition;
import io.agenthub.runtime.skill.query.QueryParam;
import io.agenthub.runtime.skill.query.SqlGuard;
import io.agenthub.runtime.source.JdbcQuerySource;
import io.agenthub.runtime.source.QuerySource;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.jdbc.JdbcTool;
import io.agenthub.runtime.tool.query.QueryTools;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.credential.SecretVault;
import io.agenthub.server.plugin.CapabilityConnections;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService.JdbcDetail;
import io.agenthub.server.security.OutboundGuard;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

/**
 * 数据源能力单元：一个可查询的库。演示数据源随服务启动创建；外部数据源既可以来自部署配置，
 * 也可以由能力自带的连接信息描述（{@link JdbcDetail}，支持 {@link SecretVault} 加密密码或环境变量引用）。
 * 外部数据源统一通过 HikariCP 连接池复用（按 URL/用户名/密码摘要缓存，带上限与空闲回收）；
 * 探活检查使用短连接，不产生常驻池。
 * 技能包里的查询在运行时绑定到 Agent 授权的数据源；能力自带的 SQL 同样变成一个工具。
 * 旧版单参数模板 {@code production-by-station} 仍按原方式装配，待演示数据迁移后移除。
 */
@Component
public class JdbcConnections {
    public static final String DATASOURCE = "datasource";
    static final String LEGACY_TEMPLATE = "production-by-station";
    private static final String SECRET_PREFIX = "capability:";
    private static final String DEMO_SQL =
            "SELECT station, production_tons FROM production WHERE station = :station ORDER BY station";
    private static final String DEMO_URL = "jdbc:h2:mem:production-demo;DB_CLOSE_DELAY=-1";
    private static final Pattern PARAM = Pattern.compile("(?s)[^\\u0000]{1,500}");
    private static final long IDLE_EVICT_MS = 10 * 60_000L;

    private record PoolKey(String url, String username, String passwordDigest) {}

    private static final class PoolEntry {
        final HikariDataSource dataSource;
        final JdbcQuerySource source;
        long lastUsedMs;

        PoolEntry(HikariDataSource dataSource, JdbcQuerySource source, long lastUsedMs) {
            this.dataSource = dataSource;
            this.source = source;
            this.lastUsedMs = lastUsedMs;
        }
    }

    private final QuerySource demo;
    private final HikariDataSource externalPool;
    private final QuerySource external;
    private final String legacySql;
    private final boolean adhoc;
    private final RuntimeCredentials credentials;
    private final SecretVault secretVault;
    private final OutboundGuard outboundGuard;
    private final int poolMaxSize;
    private final int poolMaxCount;
    private final AtomicInteger poolSeq = new AtomicInteger();
    private final LinkedHashMap<PoolKey, PoolEntry> pools = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, PoolKey> capabilityPools = new HashMap<>();

    JdbcConnections(RuntimeCredentials credentials,
                    SecretVault secretVault,
                    OutboundGuard outboundGuard,
                    @Value("${agenthub.query.url}") String url,
                    @Value("${agenthub.query.sql}") String legacySql,
                    @Value("${agenthub.query.adhoc:false}") boolean adhoc,
                    @Value("${agenthub.query.pool-max-size:6}") int poolMaxSize,
                    @Value("${agenthub.query.pool-max-count:16}") int poolMaxCount) {
        this.demo = JdbcQuerySource.embedded(DEMO_URL, "sa", "");
        var seed = new JdbcTemplate(new DriverManagerDataSource(DEMO_URL, "sa", ""));
        seed.execute("CREATE TABLE IF NOT EXISTS production (station VARCHAR(32) PRIMARY KEY, production_tons DECIMAL(10,2))");
        seed.update("MERGE INTO production (station, production_tons) KEY(station) VALUES ('ST-001', 128.50), ('ST-002', 95.75)");
        seed.execute("""
                CREATE TABLE IF NOT EXISTS daily_production (
                    report_date DATE NOT NULL,
                    station VARCHAR(32) NOT NULL,
                    region VARCHAR(32) NOT NULL,
                    production_tons DECIMAL(10,2) NOT NULL,
                    target_tons DECIMAL(10,2) NOT NULL,
                    downtime_hours DECIMAL(5,2) NOT NULL DEFAULT 0,
                    PRIMARY KEY (report_date, station)
                )
                """);
        seed.update("""
                MERGE INTO daily_production (report_date, station, region, production_tons, target_tons, downtime_hours)
                KEY(report_date, station) VALUES
                ('2026-12-15', 'ST-001', '东区', 124.20, 125.00, 0.50),
                ('2026-12-16', 'ST-001', '东区', 129.80, 125.00, 0.00),
                ('2026-12-17', 'ST-001', '东区', 126.40, 125.00, 0.20),
                ('2026-12-18', 'ST-001', '东区', 131.50, 125.00, 0.00),
                ('2026-12-19', 'ST-001', '东区', 122.90, 125.00, 1.10),
                ('2026-12-20', 'ST-001', '东区', 127.60, 125.00, 0.00),
                ('2026-12-21', 'ST-001', '东区', 128.50, 125.00, 0.00),
                ('2026-12-15', 'ST-002', '东区', 94.10, 100.00, 1.20),
                ('2026-12-16', 'ST-002', '东区', 96.30, 100.00, 0.40),
                ('2026-12-17', 'ST-002', '东区', 88.50, 100.00, 3.50),
                ('2026-12-18', 'ST-002', '东区', 99.20, 100.00, 0.00),
                ('2026-12-19', 'ST-002', '东区', 97.80, 100.00, 0.30),
                ('2026-12-20', 'ST-002', '东区', 98.40, 100.00, 0.00),
                ('2026-12-21', 'ST-002', '东区', 95.75, 100.00, 0.60),
                ('2026-12-15', 'ST-003', '西区', 142.30, 140.00, 0.00),
                ('2026-12-16', 'ST-003', '西区', 146.80, 140.00, 0.00),
                ('2026-12-17', 'ST-003', '西区', 139.20, 140.00, 0.80),
                ('2026-12-18', 'ST-003', '西区', 148.50, 140.00, 0.00),
                ('2026-12-19', 'ST-003', '西区', 144.90, 140.00, 0.20),
                ('2026-12-20', 'ST-003', '西区', 151.20, 140.00, 0.00),
                ('2026-12-21', 'ST-003', '西区', 147.60, 140.00, 0.00),
                ('2026-12-15', 'ST-004', '北区', 78.40, 82.00, 0.90),
                ('2026-12-16', 'ST-004', '北区', 80.10, 82.00, 0.50),
                ('2026-12-17', 'ST-004', '北区', 83.20, 82.00, 0.00),
                ('2026-12-18', 'ST-004', '北区', 71.60, 82.00, 4.20),
                ('2026-12-19', 'ST-004', '北区', 81.90, 82.00, 0.30),
                ('2026-12-20', 'ST-004', '北区', 84.50, 82.00, 0.00),
                ('2026-12-21', 'ST-004', '北区', 82.80, 82.00, 0.00)
                """);
        this.poolMaxSize = Math.max(1, poolMaxSize);
        this.poolMaxCount = Math.max(1, poolMaxCount);
        if (url == null || url.isBlank()) {
            this.externalPool = null;
            this.external = null;
        } else {
            this.externalPool = createPool(url.strip(), credentials.jdbcUser(), credentials.jdbcPassword());
            this.external = JdbcQuerySource.external(this.externalPool);
        }
        this.legacySql = legacySql == null ? "" : legacySql;
        this.adhoc = adhoc;
        this.credentials = credentials;
        this.secretVault = secretVault;
        this.outboundGuard = outboundGuard;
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

    /** 校验能力引用的数据源或模板可用：连接信息合规、凭据可解析、SQL 只读（不创建常驻池）。 */
    public void validate(Capability capability, String explicitSecret) {
        if (isDataSource(capability)) {
            resolveSpec(capability, explicitSecret);
            if (hasCustomQuery(capability)) queryDefinition(capability);
        } else if (isLegacyTemplate(capability)) {
            resolveSpec(capability, explicitSecret);
            if (!"demo".equals(capability.source()) && legacySql.isBlank()) {
                throw new IllegalArgumentException("请先配置外部数据源和查询模板");
            }
        } else {
            throw new IllegalArgumentException("JDBC 能力的操作须为 " + DATASOURCE + "（数据源）");
        }
    }

    /** 登记前的检查：使用短连接真实连一次库并读取产品信息；有自定义 SQL 时一并校验参数（不建立常驻池）。 */
    public CapabilityConnections.Check check(Capability capability, String explicitSecret) {
        if (!isDataSource(capability) && !isLegacyTemplate(capability)) {
            throw new IllegalArgumentException("JDBC 能力的操作须为 " + DATASOURCE + "（数据源）");
        }
        QuerySource probe = probeSource(capability, explicitSecret);
        String message = "连接成功：" + probe.describe();
        if (hasCustomQuery(capability)) {
            var params = queryDefinition(capability).params().stream().map(QueryParam::name).toList();
            message += "。自定义 SQL 只读校验通过" + (params.isEmpty() ? "" : "，参数：" + String.join("、", params));
        }
        return CapabilityConnections.Check.ok(message + "。");
    }

    /** 已授权的数据源能力 → 池化数据源。草稿试跑只会收到演示来源。 */
    public QuerySource source(Capability capability) {
        ResolvedSpec spec = resolveSpec(capability, null);
        if (spec == null) return demo;
        if (spec.useDefaultExternal()) return external;
        return pooledSource(capability.id(), spec.url(), spec.username(), spec.password());
    }

    /** 当前托管的动态外部数据源连接池数量（不含部署默认外部池与内置演示库）。 */
    public synchronized int activePoolCount() {
        return pools.size();
    }

    /** 能力变更或删除时解除池绑定；若无其他能力共享该池则立即关闭并回收。 */
    public synchronized void evict(String capabilityId) {
        if (capabilityId == null) return;
        PoolKey key = capabilityPools.remove(capabilityId);
        if (key == null) return;
        if (!capabilityPools.containsValue(key)) {
            PoolEntry removed = pools.remove(key);
            if (removed != null) closeQuietly(removed.dataSource);
        }
    }

    @PreDestroy
    public synchronized void close() {
        pools.values().forEach(entry -> closeQuietly(entry.dataSource));
        pools.clear();
        capabilityPools.clear();
        if (externalPool != null) closeQuietly(externalPool);
    }

    private QuerySource probeSource(Capability capability, String explicitSecret) {
        ResolvedSpec spec = resolveSpec(capability, explicitSecret);
        if (spec == null) return demo;
        if (spec.useDefaultExternal()) return external;
        return JdbcQuerySource.external(spec.url(), spec.username(), spec.password());
    }

    private record ResolvedSpec(String url, String username, String password, boolean useDefaultExternal) {}

    /** 返回 null 表示演示库；返回 useDefaultExternal=true 表示部署默认外部库。 */
    private ResolvedSpec resolveSpec(Capability capability, String explicitSecret) {
        if ("demo".equals(capability.source())) return null;
        if (!"external".equals(capability.source())) throw new IllegalArgumentException("无效的数据库来源");
        JdbcDetail detail = capability.jdbc();
        if (detail != null && detail.url() != null && !detail.url().isBlank()) {
            String url = detail.url().strip();
            outboundGuard.checkJdbcUrl(url);
            if (detail.username() == null || detail.username().isBlank()) {
                throw new IllegalArgumentException("请填写数据库用户名，建议使用只读账号");
            }
            String password = resolvePassword(capability.id(), detail, explicitSecret);
            return new ResolvedSpec(url, detail.username().strip(), password, false);
        }
        if (external != null) return new ResolvedSpec(null, null, null, true);
        throw new IllegalArgumentException("请填写数据库连接信息，或配置部署默认数据源（AGENTHUB_QUERY_JDBC_URL）");
    }

    private String resolvePassword(String capabilityId, JdbcDetail detail, String explicitSecret) {
        if (explicitSecret != null && !explicitSecret.isBlank()) {
            return explicitSecret.strip();
        }
        if (detail.hasSecret()) {
            return secretVault.get(SECRET_PREFIX + capabilityId)
                    .orElseThrow(() -> new IllegalStateException("已保存的数据库密码不存在，请重新编辑该能力并输入密码"));
        }
        return credentials.resolve(detail.credentialRef(), "数据库");
    }

    private synchronized QuerySource pooledSource(String capabilityId, String url, String username, String password) {
        long now = System.currentTimeMillis();
        evictIdlePools(now);
        PoolKey key = new PoolKey(url, username, sha256(password == null ? "" : password));
        PoolEntry existing = pools.get(key);
        if (existing != null) {
            existing.lastUsedMs = now;
            rebindCapability(capabilityId, key);
            return existing.source;
        }
        evictOverCapacity();
        HikariDataSource hikari = createPool(url, username, password);
        JdbcQuerySource querySource = JdbcQuerySource.external(hikari);
        pools.put(key, new PoolEntry(hikari, querySource, now));
        rebindCapability(capabilityId, key);
        return querySource;
    }

    private void rebindCapability(String capabilityId, PoolKey newKey) {
        if (capabilityId == null || capabilityId.isBlank()) return;
        PoolKey oldKey = capabilityPools.put(capabilityId, newKey);
        if (oldKey != null && !oldKey.equals(newKey) && !capabilityPools.containsValue(oldKey)) {
            PoolEntry removed = pools.remove(oldKey);
            if (removed != null) closeQuietly(removed.dataSource);
        }
    }

    private void evictIdlePools(long now) {
        Iterator<Map.Entry<PoolKey, PoolEntry>> iterator = pools.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<PoolKey, PoolEntry> entry = iterator.next();
            if (now - entry.getValue().lastUsedMs >= IDLE_EVICT_MS) {
                PoolKey key = entry.getKey();
                closeQuietly(entry.getValue().dataSource);
                iterator.remove();
                capabilityPools.values().removeIf(key::equals);
            }
        }
    }

    private void evictOverCapacity() {
        while (pools.size() >= poolMaxCount) {
            Iterator<Map.Entry<PoolKey, PoolEntry>> iterator = pools.entrySet().iterator();
            if (!iterator.hasNext()) return;
            Map.Entry<PoolKey, PoolEntry> oldest = iterator.next();
            PoolKey key = oldest.getKey();
            closeQuietly(oldest.getValue().dataSource);
            iterator.remove();
            capabilityPools.values().removeIf(key::equals);
        }
    }

    private HikariDataSource createPool(String url, String username, String password) {
        var config = new HikariConfig();
        config.setPoolName("agenthub-ext-" + poolSeq.incrementAndGet());
        config.setJdbcUrl(url);
        config.setUsername(username == null ? "" : username);
        config.setPassword(password == null ? "" : password);
        config.setReadOnly(true);
        config.setMinimumIdle(0);
        config.setMaximumPoolSize(poolMaxSize);
        config.setIdleTimeout(60_000L);
        config.setConnectionTimeout(5_000L);
        config.setValidationTimeout(3_000L);
        config.setKeepaliveTime(0L);
        config.setInitializationFailTimeout(-1L);
        config.setDataSourceProperties(JdbcQuerySource.readOnlyProperties(url));
        return new HikariDataSource(config);
    }

    private static void closeQuietly(HikariDataSource ds) {
        try {
            ds.close();
        } catch (RuntimeException ignored) {
            // 关闭阶段吞掉异常，避免影响其他池回收或服务退出。
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256 算法", e);
        }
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
