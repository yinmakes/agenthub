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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

class EvalWorkflowTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private URI api;

    @Test
    void runsDeterministicEvalSuiteAndComparesAgainstBaseline(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");

            // 预置演示回归集直接可运行且通过
            var seeded = call("GET", "evals", null, 200);
            assertTrue(seeded.size() >= 1);
            var seededRun = awaitEval(call("POST", "evals/station-production-regression/runs", Map.of(), 202).path("id").asText());
            assertEquals("COMPLETED", seededRun.at("/run/status").asText());
            assertEquals(2, seededRun.at("/run/passCount").asInt());
            assertEquals(0, seededRun.at("/run/failCount").asInt());
            assertFalse(seededRun.at("/results/0/runId").asText().isBlank());

            // 自定义回归集：一条通过、一条因期望内容不匹配失败
            String suiteId = call("POST", "evals", Map.of(
                    "name", "断言检验集",
                    "description", "检验通过与失败判定",
                    "agentId", "production-demo",
                    "cases", List.of(
                            Map.of("id", "c1", "name", "ST-001 正确", "task", "生成 ST-001 生产报表",
                                    "assertions", Map.of("mustCallTools", List.of("production_by_station"),
                                            "outputContains", List.of("128.50"))),
                            Map.of("id", "c2", "name", "ST-001 错值", "task", "生成 ST-001 生产报表",
                                    "assertions", Map.of("outputContains", List.of("999.99")))
                    )), 201).path("id").asText();
            var first = awaitEval(call("POST", "evals/" + suiteId + "/runs", Map.of(), 202).path("id").asText());
            assertEquals(1, first.at("/run/passCount").asInt());
            assertEquals(1, first.at("/run/failCount").asInt());
            assertTrue(first.at("/results/1/failures").toString().contains("999.99"));

            // 修复用例断言后重跑并与基线对比，应检出 1 条 FIXED
            call("PUT", "evals/" + suiteId, Map.of(
                    "name", "断言检验集",
                    "description", "已修正预期",
                    "agentId", "production-demo",
                    "cases", List.of(
                            Map.of("id", "c1", "name", "ST-001 正确", "task", "生成 ST-001 生产报表",
                                    "assertions", Map.of("mustCallTools", List.of("production_by_station"),
                                            "outputContains", List.of("128.50"))),
                            Map.of("id", "c2", "name", "ST-001 已修正", "task", "生成 ST-001 生产报表",
                                    "assertions", Map.of("outputContains", List.of("128.50")))
                    )), 200);
            var second = awaitEval(call("POST", "evals/" + suiteId + "/runs", Map.of(), 202).path("id").asText());
            assertEquals(2, second.at("/run/passCount").asInt());
            var diff = call("GET", "eval-runs/" + second.at("/run/id").asText()
                    + "/compare?baseId=" + first.at("/run/id").asText(), null, 200);
            assertEquals(1, diff.path("passDelta").asInt());
            assertEquals(1, diff.path("fixed").asInt());
            assertEquals(0, diff.path("regressed").asInt());

            call("DELETE", "evals/" + suiteId, null, 204);
        }
    }

    private JsonNode awaitEval(String evalRunId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            var detail = call("GET", "eval-runs/" + evalRunId, null, 200);
            String status = detail.at("/run/status").asText();
            if (!List.of("QUEUED", "RUNNING").contains(status)) {
                return detail;
            }
            Thread.sleep(150);
        }
        throw new AssertionError("评测未在时限内完成: " + evalRunId);
    }

    private JsonNode call(String method, String path, Object body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response::body);
        return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
    }
}
