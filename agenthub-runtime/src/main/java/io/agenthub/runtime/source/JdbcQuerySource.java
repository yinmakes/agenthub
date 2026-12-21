package io.agenthub.runtime.source;

import io.agenthub.runtime.skill.query.SqlGuard;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * 基于 JDBC 的 {@link QuerySource}。只读由三层保证：连接属性（PG 强制只读事务与语句超时）、
 * {@link SqlGuard} 词法兜底，以及查询超时与行数上限。数据库账号本身的权限是最后一道。
 */
public final class JdbcQuerySource implements QuerySource {
    private static final int QUERY_TIMEOUT_SECONDS = 5;
    private static final int MAX_ROWS = 30;
    private static final Set<String> SYSTEM_SCHEMAS = Set.of("pg_catalog", "information_schema", "pg_toast");

    private final DataSource dataSource;
    private final NamedParameterJdbcTemplate jdbc;
    private volatile String description;

    private JdbcQuerySource(DataSource dataSource, boolean readOnly) {
        this.dataSource = readOnly ? readOnlyDataSource(dataSource) : dataSource;
        var template = new JdbcTemplate(this.dataSource);
        template.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        template.setMaxRows(MAX_ROWS);
        this.jdbc = new NamedParameterJdbcTemplate(template);
    }

    /** 使用外部托管连接池（如 HikariCP）构建只读数据源。 */
    public static JdbcQuerySource external(DataSource dataSource) {
        return new JdbcQuerySource(Objects.requireNonNull(dataSource, "dataSource"), true);
    }

    /** 用只读账号连接外部库；PG 额外通过连接参数强制只读事务，其余驱动尝试 setReadOnly(true)。 */
    public static JdbcQuerySource external(String url, String user, String password) {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("缺少数据源 JDBC 地址");
        var source = new DriverManagerDataSource(url, user == null ? "" : user, password == null ? "" : password);
        source.setConnectionProperties(readOnlyProperties(url));
        return new JdbcQuerySource(source, true);
    }

    /** 内置演示库，不需要只读强制。 */
    public static JdbcQuerySource embedded(String url, String user, String password) {
        return new JdbcQuerySource(new DriverManagerDataSource(url, user, password), false);
    }

    private static DataSource readOnlyDataSource(DataSource delegate) {
        return new DelegatingDataSource(delegate) {
            @Override
            public Connection getConnection() throws SQLException {
                return markReadOnly(super.getConnection());
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return markReadOnly(super.getConnection(username, password));
            }
        };
    }

    private static Connection markReadOnly(Connection connection) {
        try {
            connection.setReadOnly(true);
        } catch (SQLException ignored) {
            // 部分 JDBC 驱动不支持动态切换只读状态，仍由账号权限、PG 参数与 SqlGuard 保障。
        }
        return connection;
    }

    @Override
    public List<Map<String, Object>> query(String sql, Map<String, Object> params) {
        SqlGuard.requireReadOnly(sql);
        return jdbc.queryForList(sql, params == null ? Map.of() : params);
    }

    @Override
    public List<Map<String, Object>> tables() {
        return metadata(meta -> {
            var tables = new ArrayList<Map<String, Object>>();
            try (ResultSet rows = meta.getTables(null, null, "%", new String[] {"TABLE", "BASE TABLE", "VIEW"})) {
                while (rows.next()) {
                    String schema = rows.getString("TABLE_SCHEM");
                    if (schema != null && SYSTEM_SCHEMAS.contains(schema.toLowerCase(Locale.ROOT))) continue;
                    tables.add(row("schema", schema, "name", rows.getString("TABLE_NAME"),
                            "type", rows.getString("TABLE_TYPE")));
                }
            }
            return tables;
        });
    }

    @Override
    public List<Map<String, Object>> columns(String table) {
        String schema = null;
        String name = table;
        int dot = table.lastIndexOf('.');
        if (dot >= 0) {
            schema = table.substring(0, dot);
            name = table.substring(dot + 1);
        }
        String owner = schema;
        // 未加引号的标识符：H2 存成大写，PostgreSQL 存成小写。按原样、大写、小写各试一次。
        for (String candidate : new java.util.LinkedHashSet<>(
                List.of(name, name.toUpperCase(Locale.ROOT), name.toLowerCase(Locale.ROOT)))) {
            var columns = metadata(meta -> {
                var found = new ArrayList<Map<String, Object>>();
                try (ResultSet rows = meta.getColumns(null, owner, candidate, "%")) {
                    while (rows.next()) {
                        found.add(row("name", rows.getString("COLUMN_NAME"), "type", rows.getString("TYPE_NAME"),
                                "nullable", rows.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls));
                    }
                }
                return found;
            });
            if (!columns.isEmpty()) return columns;
        }
        return List.of();
    }

    @Override
    public String describe() {
        String cached = description;
        if (cached != null) return cached;
        cached = metadata(meta -> meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion()
                + " / " + meta.getUserName());
        description = cached;
        return cached;
    }

    @FunctionalInterface
    private interface MetadataWork<T> {
        T apply(DatabaseMetaData meta) throws SQLException;
    }

    private <T> T metadata(MetadataWork<T> work) {
        try (Connection connection = dataSource.getConnection()) {
            return work.apply(connection.getMetaData());
        } catch (SQLException e) {
            throw new IllegalStateException("读取数据源元数据失败：" + e.getMessage(), e);
        }
    }

    private static Map<String, Object> row(Object... pairs) {
        var row = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) row.put((String) pairs[i], pairs[i + 1]);
        return row;
    }

    public static Properties readOnlyProperties(String url) {
        var properties = new Properties();
        if (url.startsWith("jdbc:postgresql:")) {
            properties.setProperty("options", "-c default_transaction_read_only=on -c statement_timeout=5000");
            properties.setProperty("connectTimeout", "5");
            properties.setProperty("socketTimeout", "8");
        }
        return properties;
    }
}
