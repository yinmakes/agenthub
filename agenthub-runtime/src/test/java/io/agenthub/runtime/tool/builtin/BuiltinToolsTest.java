package io.agenthub.runtime.tool.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BuiltinToolsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void mathExpressionEvaluatesPreciselyAndRejectsInvalidInput() {
        assertEquals(0, new BigDecimal("0.3").compareTo(MathExpression.evaluate("0.1 + 0.2")));
        assertEquals(0, new BigDecimal("14").compareTo(MathExpression.evaluate("2 + 3 * 4")));
        assertEquals(0, new BigDecimal("20").compareTo(MathExpression.evaluate("(2 + 3) * 4")));
        assertEquals(0, new BigDecimal("-3.5").compareTo(MathExpression.evaluate("-7 / 2")));
        assertEquals(0, new BigDecimal("3.14").compareTo(MathExpression.evaluate("round(3.14159, 2)")));
        assertEquals(0, new BigDecimal("8").compareTo(MathExpression.evaluate("pow(2, 3)")));
        assertEquals(0, new BigDecimal("1").compareTo(MathExpression.evaluate("min(3, 1, 2)")));
        assertEquals(0, new BigDecimal("5").compareTo(MathExpression.evaluate("max(abs(-5), 2)")));
        assertEquals(0, new BigDecimal("1").compareTo(MathExpression.evaluate("10 % 3")));

        assertThrows(IllegalArgumentException.class, () -> MathExpression.evaluate("1 / 0"));
        assertThrows(IllegalArgumentException.class, () -> MathExpression.evaluate("pow(2, 99)"));
        assertThrows(IllegalArgumentException.class, () -> MathExpression.evaluate("exec('rm')"));
        assertThrows(IllegalArgumentException.class, () -> MathExpression.evaluate("(1 + 2"));
    }

    @Test
    void allBuiltinToolsWorkViaToolkit() throws Exception {
        var toolkit = new Toolkit();
        BuiltinTools.bindings(List.of(BuiltinTools.DATETIME, BuiltinTools.CALCULATOR, BuiltinTools.EXPORT))
                .forEach(binding -> binding.register(toolkit));
        assertEquals(6, toolkit.getToolNames().size());

        // 1. 当前时间
        JsonNode now = JSON.readTree(callOk(toolkit, "util_current_time", Map.of()));
        assertEquals("Asia/Shanghai", now.path("timezone").asText());
        assertTrue(now.path("date").asText().matches("\\d{4}-\\d{2}-\\d{2}"));

        // 2. 日期区间（含闰年 2024-02）
        JsonNode leap = JSON.readTree(callOk(toolkit, "util_date_range",
                Map.of("preset", "last_month", "baseDate", "2024-03-15")));
        assertEquals("2024-02-01", leap.path("startDate").asText());
        assertEquals("2024-02-29", leap.path("endDate").asText());
        assertEquals(29, leap.path("days").asInt());
        assertEquals("2023-02-01", leap.path("yoyStartDate").asText());
        assertEquals("2023-02-28", leap.path("yoyEndDate").asText());

        // 3. 精确计算
        JsonNode calc = JSON.readTree(callOk(toolkit, "util_calculate",
                Map.of("expression", "(128.5 - 95.75) / 95.75", "scale", 4)));
        assertEquals("0.342", calc.path("result").asText());
        assertEquals("34.2037%", calc.path("percent").asText());

        // 4. 分组统计：分别验证 JSON 字符串与 List 对象两种入参形态
        String rowsStr = """
                [{"station":"ST-001","tons":128.50},{"station":"ST-002","tons":95.75},{"station":"ST-001","tons":71.50}]
                """;
        JsonNode statsFromStr = JSON.readTree(callOk(toolkit, "util_table_stats",
                Map.of("rowsJson", rowsStr, "valueColumn", "tons", "groupBy", "station")));
        assertEquals("295.75", statsFromStr.path("sum").asText());
        assertEquals("ST-001", statsFromStr.at("/groups/0/station").asText());
        assertEquals("200", statsFromStr.at("/groups/0/sum").asText());

        List<Map<String, Object>> rowsList = List.of(
                Map.of("station", "ST-001", "tons", 100),
                Map.of("station", "ST-002", "tons", 50));
        JsonNode statsFromList = JSON.readTree(callOk(toolkit, "util_table_stats",
                Map.of("rowsJson", rowsList, "valueColumn", "tons")));
        assertEquals("150", statsFromList.path("sum").asText());
        assertEquals("75", statsFromList.path("avg").asText());

        // 5. 表格导出：CSV 中文与特殊字符转义 + Markdown
        List<Map<String, Object>> exportRows = List.of(
                Map.of("站点", "采油一队,北区", "备注", "正常\"运行\"", "产量", 128.5));
        String csv = callOk(toolkit, "util_format_table",
                Map.of("rowsJson", exportRows, "format", "csv", "columns", "站点,产量,备注"));
        assertEquals("站点,产量,备注\n\"采油一队,北区\",128.5,\"正常\"\"运行\"\"\"", csv);

        String md = callOk(toolkit, "util_format_table",
                Map.of("rowsJson", List.of(Map.of("name", "A|B", "val", "1\n2")),
                        "format", "markdown", "columns", "name,val"));
        assertTrue(md.contains("| A\\|B | 1<br>2 |"), md);

        // 6. 图表生成：bar / line 多系列 / pie / 非法类型
        String barOut = callOk(toolkit, "util_render_chart", Map.of(
                "rowsJson", List.of(
                        Map.of("STATION", "ST-001", "TOTAL_TONS", 890.5),
                        Map.of("STATION", "ST-002", "TOTAL_TONS", 670.2)),
                "chartType", "bar", "title", "各站产量", "xColumn", "station", "yColumn", "total_tons", "unit", "吨"));
        assertTrue(barOut.startsWith("```chart\n") && barOut.endsWith("\n```"), barOut);
        JsonNode barJson = JSON.readTree(barOut.substring("```chart\n".length(), barOut.length() - "\n```".length()));
        assertEquals("bar", barJson.path("type").asText());
        assertEquals("ST-001", barJson.at("/labels/0").asText());
        assertEquals(890.5, barJson.at("/series/0/values/0").asDouble());

        String lineOut = callOk(toolkit, "util_render_chart", Map.of(
                "rowsJson", List.of(
                        Map.of("d", "12-15", "s", "实际", "v", 100),
                        Map.of("d", "12-15", "s", "目标", "v", 110),
                        Map.of("d", "12-16", "s", "实际", "v", 120),
                        Map.of("d", "12-16", "s", "目标", "v", 110)),
                "chartType", "line", "title", "趋势", "xColumn", "d", "yColumn", "v", "seriesColumn", "s"));
        JsonNode lineJson = JSON.readTree(lineOut.substring("```chart\n".length(), lineOut.length() - "\n```".length()));
        assertEquals(2, lineJson.path("series").size());

        String pieOut = callOk(toolkit, "util_render_chart", Map.of(
                "rowsJson", List.of(
                        Map.of("region", "东区", "tons", 200),
                        Map.of("region", "东区", "tons", 100),
                        Map.of("region", "西区", "tons", 150)),
                "chartType", "pie", "title", "片区占比", "xColumn", "region", "yColumn", "tons", "unit", "吨"));
        JsonNode pieJson = JSON.readTree(pieOut.substring("```chart\n".length(), pieOut.length() - "\n```".length()));
        assertEquals("pie", pieJson.path("type").asText());
        assertEquals(300.0, pieJson.at("/series/0/values/0").asDouble());

        ToolResultBlock badChart = call(toolkit, "util_render_chart", Map.of(
                "rowsJson", "[]", "chartType", "scatter", "title", "x", "xColumn", "a", "yColumn", "b"));
        assertEquals(ToolResultState.ERROR, badChart.getState());

        // 非法参数应返回错误状态而非抛未捕获异常
        ToolResultBlock bad = call(toolkit, "util_calculate", Map.of("expression", "1 / 0"));
        assertEquals(ToolResultState.ERROR, bad.getState());
    }

    private static String callOk(Toolkit toolkit, String name, Map<String, Object> input) {
        ToolResultBlock result = call(toolkit, name, input);
        assertEquals(ToolResultState.SUCCESS, result.getState(), () -> name + " -> " + result.getOutput());
        return result.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .reduce("", String::concat);
    }

    private static ToolResultBlock call(Toolkit toolkit, String name, Map<String, Object> input) {
        var block = ToolUseBlock.builder().id("t1").name(name).input(input).build();
        var result = toolkit.getTool(name).callAsync(ToolCallParam.builder()
                .toolUseBlock(block).input(input).build()).block(Duration.ofSeconds(5));
        assertNotNull(result);
        return result;
    }
}
