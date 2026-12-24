package io.agenthub.runtime.skill.query;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QueryManifestTest {
    @Test
    void readsManifestWithTypeConversionAndCastSafeParameters() {
        var resources = Map.of(
                "queries/queries.yaml", """
                        queries:
                          report_by_name:
                            description: 按名称查报表
                            params:
                              keyword:
                                description: 名称关键字
                                pattern: "[a-z]{1,8}"
                              day:
                                description: 日期
                                type: date
                          all_reports:
                            description: 全部报表
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/report_by_name.sql", """
                        -- 注释里的 :fake 不算参数
                        SELECT id FROM reports WHERE name LIKE '%' || :keyword || '%' AND created::date = :day AND note = 'a:b'
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/all_reports.sql", "SELECT id FROM reports".getBytes(StandardCharsets.UTF_8));

        var queries = QueryManifest.read(resources);
        assertEquals(List.of("report_by_name", "all_reports"), queries.stream().map(QueryDefinition::name).toList());

        var query = queries.getFirst();
        assertEquals(List.of("keyword", "day"), query.params().stream().map(QueryParam::name).toList());
        assertEquals(LocalDate.parse("2026-01-31"), query.bind(Map.of("keyword", "abc", "day", "2026-01-31")).get("day"));
        assertEquals("abc", query.bind(Map.of("keyword", "abc", "day", "2026-01-31")).get("keyword"));
        assertTrue(queries.get(1).params().isEmpty());
    }

    @Test
    void rejectsDeclarationThatDisagreesWithSql() {
        var manifest = """
                queries:
                  q:
                    description: 查询
                    params:
                      missing:
                        description: SQL 里没有这个参数
                """.getBytes(StandardCharsets.UTF_8);
        var e = assertThrows(IllegalArgumentException.class,
                () -> QueryManifest.read(Map.of("queries/queries.yaml", manifest,
                        "queries/q.sql", "SELECT 1".getBytes(StandardCharsets.UTF_8))));
        assertTrue(e.getMessage().contains("不一致"), e.getMessage());
    }

    @Test
    void rejectsNonSelectAndReservedNames() {
        var e = assertThrows(IllegalArgumentException.class, () -> QueryManifest.read(Map.of(
                "queries/queries.yaml", """
                        queries:
                          delete_all:
                            description: 删除
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/delete_all.sql", "DELETE FROM reports".getBytes(StandardCharsets.UTF_8))));
        assertTrue(e.getMessage().contains("SELECT"), e.getMessage());

        var reserved = assertThrows(IllegalArgumentException.class, () -> QueryManifest.read(Map.of(
                "queries/queries.yaml", """
                        queries:
                          db_evil:
                            description: 保留前缀
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/db_evil.sql", "SELECT 1".getBytes(StandardCharsets.UTF_8))));
        assertTrue(reserved.getMessage().contains("db_"), reserved.getMessage());
    }

    @Test
    void rejectsSemicolonsAndMissingSqlFile() {
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.requireReadOnly("SELECT 1; DROP TABLE x"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.requireReadOnly("WITH x AS (SELECT 1); SELECT * FROM x"));
        assertThrows(IllegalArgumentException.class,
                () -> SqlGuard.requireReadOnly("WITH d AS (DELETE FROM production RETURNING *) SELECT * FROM d"));
        assertDoesNotThrow(() -> SqlGuard.requireReadOnly("SELECT created_at, updated_at FROM production WHERE station = :station"));
        assertDoesNotThrow(() -> SqlGuard.requireReadOnly("SELECT REPLACE(name, '-', '_') FROM reports"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.requireReadOnly("REPLACE INTO reports VALUES (1)"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.requireReadOnly("WITH r AS (SELECT 1) REPLACE INTO x VALUES (1)"));
        var e = assertThrows(IllegalArgumentException.class, () -> QueryManifest.read(Map.of(
                "queries/queries.yaml", """
                        queries:
                          nope:
                            description: 没有 SQL 文件
                        """.getBytes(StandardCharsets.UTF_8))));
        assertTrue(e.getMessage().contains("nope.sql"), e.getMessage());
    }

    @Test
    void paramPatternsFollowDeclaredType() {
        var date = new QueryParam("day", "日期", java.util.regex.Pattern.compile("\\d{4}-\\d{2}-\\d{2}"), QueryParam.Type.DATE);
        assertThrows(IllegalArgumentException.class, () -> date.convert("2026-13-40"));
        assertThrows(IllegalArgumentException.class, () -> date.convert("not-a-date"));
        assertEquals(LocalDate.of(2026, 1, 1), date.convert("2026-01-01"));

        var integer = new QueryParam("days", "天数", java.util.regex.Pattern.compile("-?\\d{1,18}"), QueryParam.Type.INTEGER);
        assertEquals(Integer.valueOf(30), integer.convert("30"));
        assertEquals(Long.valueOf(3_000_000_000L), integer.convert("3000000000"));
    }
}
