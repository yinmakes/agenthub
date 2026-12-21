package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.server.AgentHubApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

/** 验证预置的「问数与图表分析助手」端到端跑通：SQL 查询 → 精确统计 → 图表块输出。 */
class DataQaChartsWorkflowTest {
    private static final Pattern CHART_BLOCK = Pattern.compile("```chart\\s*(\\{[\\s\\S]*?})\\s*```");
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void runsEndToEndDataQaAndProducesChartBlock(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=", "--agenthub.model-api-key=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:data-qa-charts-" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");

            // 1. 确认预置智能体已注入且绑定 production_db + 3 组内置基础工具
            var studio = call(api, "GET", "studio", null, 200);
            JsonNode demoAgent = null;
            for (var agent : studio.path("agents")) {
                if ("data-qa-charts-demo".equals(agent.path("id").asText())) {
                    demoAgent = agent;
                    break;
                }
            }
            assertNotNull(demoAgent, "应预置 data-qa-charts-demo 智能体");
            assertEquals("production_db", demoAgent.path("capabilityIds").get(0).asText());
            assertEquals(3, demoAgent.path("builtinTools").size());

            // 2. 发起问数与图表分析任务
            var enqueued = call(api, "POST", "runs", Map.of(
                    "agentId", "data-qa-charts-demo",
                    "task", "统计各采油站近7天总产量并生成柱状图"), 202);
            var completed = awaitRun(api, enqueued.path("id").asText());
            assertEquals("SUCCEEDED", completed.path("status").asText(), completed::toString);

            // 3. 验证 Trace 完整经过：station_summary → util_table_stats → util_render_chart
            String traceText = completed.path("trace").toString();
            assertTrue(traceText.contains("station_summary"), traceText);
            assertTrue(traceText.contains("util_table_stats"), traceText);
            assertTrue(traceText.contains("util_render_chart"), traceText);

            // 4. 验证输出包含合法 ```chart ... ``` JSON 且覆盖 ST-001~ST-004 真实聚合数据
            String output = completed.path("output").asText();
            Matcher matcher = CHART_BLOCK.matcher(output);
            assertTrue(matcher.find(), () -> "输出应包含 ```chart``` 代码块：" + output);
            JsonNode chart = json.readTree(matcher.group(1));
            assertEquals("bar", chart.path("type").asText());
            assertEquals("吨", chart.path("unit").asText());
            assertEquals(4, chart.path("labels").size());
            String labels = chart.path("labels").toString();
            for (String station : List.of("ST-001", "ST-002", "ST-003", "ST-004")) {
                assertTrue(labels.contains(station), labels);
            }
            assertEquals(4, chart.at("/series/0/values").size());
            assertTrue(chart.at("/series/0/values/0").asDouble() > 500, chart::toString);
        }
    }

    private JsonNode awaitRun(URI api, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            var run = call(api, "GET", "runs/" + runId, null, 200);
            String status = run.path("status").asText();
            if (!"QUEUED".equals(status) && !"RUNNING".equals(status)) return run;
            Thread.sleep(100);
        }
        fail("运行超时未完成：" + runId);
        return null;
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
