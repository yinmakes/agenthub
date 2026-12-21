package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.server.AgentHubApplication;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.plugin.ToolAssembler;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** 验证平台内置基础工具组与外部能力严格隔离，可在智能体配置、草稿试跑与运行时装配中独立启用。 */
class BuiltinToolsWorkflowTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void builtinToolsAreSeparateFromCapabilitiesAndAssembleOnDemand(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=", "--agenthub.model-api-key=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:builtin-tools-" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");

            // 1. /api/studio 独立返回 builtinTools（3 组），capabilities 不包含 util_* 工具
            var studio = call(api, "GET", "studio", null, 200);
            assertEquals(3, studio.path("builtinTools").size());
            studio.path("capabilities").forEach(cap ->
                    assertFalse(cap.path("id").asText().startsWith("util_")));

            // 2. 禁止用户登记 util_ 前缀能力（避免冲突）
            var reserved = call(api, "POST", "capabilities", Map.of(
                    "id", "util_fake", "description", "冲突测试", "kind", "HTTP",
                    "source", "external", "operation", "/x"), 400);
            assertTrue(reserved.path("message").asText().contains("保留名称"), reserved::toString);

            // 3. 创建智能体时拒绝未知内置工具组
            var invalid = call(api, "POST", "agents", Map.of(
                    "name", "非法工具组", "instructions", "测试",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of(),
                    "builtinTools", List.of("shell_exec")), 400);
            assertTrue(invalid.path("message").asText().contains("未知"), invalid::toString);

            // 4. 创建绑定全部 3 组内置工具的智能体，并更新为仅保留 calculator + export
            var created = call(api, "POST", "agents", Map.of(
                    "name", "财务计算助手", "instructions", "用内置工具精确计算并导出表格",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of(),
                    "builtinTools", List.of("datetime", "calculator", "export")), 201);
            String agentId = created.path("id").asText();
            assertEquals(3, created.path("builtinTools").size());

            // 5. ToolAssembler 校验并装配全部 5 个内置工具，实际调用验证精确结果
            var assembler = context.getBean(ToolAssembler.class);
            var pack = new SkillPack("---\nname: t\ndescription: 测试\n---\n测试", Map.of());
            List<String> expectedNames = List.of(
                    "util_current_time", "util_date_range", "util_calculate", "util_table_stats",
                    "util_format_table", "util_render_chart");
            assertEquals(expectedNames, assembler.check(List.of(), pack, List.of("datetime", "calculator", "export")));

            var toolkit = new Toolkit();
            assembler.assemble(List.of(), pack, List.of("datetime", "calculator", "export"))
                    .forEach(binding -> binding.register(toolkit));
            assertEquals(6, toolkit.getToolNames().size());

            String calcOut = callTool(toolkit, "util_calculate", Map.of("expression", "0.1 + 0.2", "scale", 2));
            assertEquals("0.3", json.readTree(calcOut).path("result").asText());

            String rangeOut = callTool(toolkit, "util_date_range", Map.of("preset", "last_month", "baseDate", "2026-05-10"));
            assertEquals("2026-04-01", json.readTree(rangeOut).path("startDate").asText());
            assertEquals("2026-04-30", json.readTree(rangeOut).path("endDate").asText());

            String statsOut = callTool(toolkit, "util_table_stats", Map.of(
                    "rowsJson", "[{\"dept\":\"A\",\"v\":10},{\"dept\":\"B\",\"v\":30}]",
                    "valueColumn", "v", "groupBy", "dept"));
            assertEquals("40", json.readTree(statsOut).path("sum").asText());

            String csvOut = callTool(toolkit, "util_format_table", Map.of(
                    "rowsJson", "[{\"k\":\"甲\",\"v\":12}]", "format", "csv"));
            assertEquals("k,v\n甲,12", csvOut);

            String timeOut = callTool(toolkit, "util_current_time", Map.of());
            assertTrue(json.readTree(timeOut).has("today"));

            // 6. 更新内置工具组
            var updated = call(api, "PUT", "agents/" + agentId, Map.of(
                    "name", "财务计算助手", "instructions", "仅保留计算与导出",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of(),
                    "builtinTools", List.of("calculator", "export")), 200);
            assertEquals(2, updated.path("builtinTools").size());

            // 7. 旧格式 Agent（无 builtinTools 字段）兼容读取为空列表
            var jdbc = context.getBean(JdbcTemplate.class);
            jdbc.update("INSERT INTO catalog (kind, id, payload, modified_at) VALUES (?, ?, ?, ?)",
                    "agent", "legacy-agent",
                    "{\"id\":\"legacy-agent\",\"name\":\"旧智能体\",\"instructions\":\"兼容测试\",\"releaseId\":\"production-report-v1\",\"capabilityIds\":[]}",
                    1L);
            var legacy = context.getBean(AgentService.class).require("legacy-agent");
            assertEquals(List.of(), legacy.builtinTools());
        }
    }

    private static String callTool(Toolkit toolkit, String name, Map<String, Object> input) {
        var block = ToolUseBlock.builder().id("c1").name(name).input(input).build();
        var result = toolkit.getTool(name).callAsync(ToolCallParam.builder()
                .toolUseBlock(block).input(input).build()).block(Duration.ofSeconds(5));
        assertNotNull(result);
        assertEquals(ToolResultState.SUCCESS, result.getState(), () -> name + " -> " + result.getOutput());
        return result.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .reduce("", String::concat);
    }

    private JsonNode call(URI api, String method, String path, Object body, int expected) throws Exception {
        var builder = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(10));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        }
        var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), () -> method + " " + path + " -> " + response.body());
        return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
    }
}
