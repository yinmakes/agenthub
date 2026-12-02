package io.agenthub.runtime.tool.query;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agenthub.runtime.skill.query.QueryDefinition;
import io.agenthub.runtime.skill.query.QueryParam;
import io.agenthub.runtime.source.JdbcQuerySource;
import io.agenthub.runtime.source.QuerySource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QueryToolsTest {
    private static final String URL = "jdbc:h2:mem:query-tools;DB_CLOSE_DELAY=-1";
    private QuerySource source;

    @BeforeEach
    void seed() {
        source = JdbcQuerySource.embedded(URL, "sa", "");
        admin().execute("CREATE TABLE IF NOT EXISTS production (station VARCHAR(32) PRIMARY KEY, production_tons DECIMAL(10,2), report_day DATE)");
    }

    @AfterEach
    void drop() {
        admin().execute("DROP ALL OBJECTS");
    }

    private static org.springframework.jdbc.core.JdbcTemplate admin() {
        return new org.springframework.jdbc.core.JdbcTemplate(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(URL, "sa", ""));
    }

    @Test
    void skillQueryToolValidatesTypesAndReturnsJson() {
        var definition = new QueryDefinition("by_day", "按日期查产量", "SELECT station, report_day FROM production WHERE report_day = :day",
                List.of(new QueryParam("day", "日期", Pattern.compile("\\d{4}-\\d{2}-\\d{2}"), QueryParam.Type.DATE)));
        admin().update("INSERT INTO production VALUES ('ST-001', 128.50, DATE '2026-01-05')");

        var toolkit = new Toolkit();
        QueryTools.skillQuery(definition, source).register(toolkit);
        var tool = toolkit.getTool("by_day");

        var invalid = tool.callAsync(call(Map.of("day", "not-a-date"))).block(Duration.ofSeconds(3));
        assertNotEquals(ToolResultState.SUCCESS, invalid.getState());
        assertTrue(text(invalid).contains("无效"), text(invalid));

        var impossible = tool.callAsync(call(Map.of("day", "2026-13-40"))).block(Duration.ofSeconds(3));
        assertNotEquals(ToolResultState.SUCCESS, impossible.getState());
        assertTrue(text(impossible).contains("查询失败"), text(impossible));

        var valid = tool.callAsync(call(Map.of("day", "2026-01-05"))).block(Duration.ofSeconds(3));
        assertEquals(ToolResultState.SUCCESS, valid.getState());
        assertTrue(text(valid).contains("ST-001"), text(valid));
        assertTrue(text(valid).contains("2026-01-05"), text(valid));
    }

    @Test
    void baseToolsExposeMetadataAndGuardAdhocQuery() {
        var toolkit = new Toolkit();
        QueryTools.baseTools(source, true).forEach(binding -> binding.register(toolkit));
        var tables = toolkit.getTool(QueryTools.LIST_TABLES).callAsync(call(Map.of())).block(Duration.ofSeconds(3));
        assertTrue(text(tables).contains("PRODUCTION"), text(tables));
        assertFalse(text(tables).contains("INFORMATION_SCHEMA"), text(tables));

        var columns = toolkit.getTool(QueryTools.DESCRIBE_TABLE).callAsync(call(Map.of("table", "production"))).block(Duration.ofSeconds(3));
        assertTrue(text(columns).contains("STATION"), text(columns));

        var readOnly = toolkit.getTool(QueryTools.QUERY).callAsync(call(Map.of("sql", "SELECT COUNT(*) AS n FROM production"))).block(Duration.ofSeconds(3));
        assertTrue(text(readOnly).contains(":0"), text(readOnly));
        var write = toolkit.getTool(QueryTools.QUERY).callAsync(call(Map.of("sql", "DELETE FROM production"))).block(Duration.ofSeconds(3));
        assertNotEquals(ToolResultState.SUCCESS, write.getState());
        assertTrue(text(write).contains("SELECT"), text(write));
    }

    @Test
    void adhocToolIsAbsentUnlessEnabled() {
        var toolkit = new Toolkit();
        QueryTools.baseTools(source, false).forEach(binding -> binding.register(toolkit));
        assertNotNull(toolkit.getTool(QueryTools.LIST_TABLES));
        assertNull(toolkit.getTool(QueryTools.QUERY));
    }

    private static ToolCallParam call(Map<String, Object> input) {
        var use = ToolUseBlock.builder().id("call-1").name("any").input(input).build();
        return ToolCallParam.builder().toolUseBlock(use).input(input).build();
    }

    private static String text(ToolResultBlock result) {
        return result.getOutput().stream().filter(TextBlock.class::isInstance).map(TextBlock.class::cast)
                .map(TextBlock::getText).reduce("", String::concat);
    }
}
