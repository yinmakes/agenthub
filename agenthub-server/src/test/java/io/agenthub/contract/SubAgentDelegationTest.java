package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.server.AgentHubApplication;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** 验证多 Agent 主从动态委派（V007 迁移、环路/删除保护、并发子专家委派、模型分层与离线总控演示）。 */
class SubAgentDelegationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void delegatesInParallelWithModelTieringAndEnforcesCycleAndDeleteProtection(@TempDir Path workspace) throws Exception {
        var coordModelHits = new AtomicInteger(0);
        var specialistModelHits = new AtomicInteger(0);
        var mockOpenAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockOpenAi.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                JsonNode req = JSON.readTree(exchange.getRequestBody());
                String model = req.path("model").asText();
                JsonNode messages = req.path("messages");
                String sse;
                if ("coordinator-model".equals(model)) {
                    coordModelHits.incrementAndGet();
                    boolean hasToolResult = messages.toString().contains("\"role\":\"tool\"");
                    if (!hasToolResult) {
                        JsonNode tools = req.path("tools");
                        var delegateNames = new java.util.ArrayList<String>();
                        for (JsonNode tool : tools) {
                            String name = tool.path("function").path("name").asText();
                            if (name.startsWith("delegate_")) delegateNames.add(name);
                        }
                        assertEquals(2, delegateNames.size(), () -> "Tools: " + tools);
                        String toolA = delegateNames.get(0);
                        String toolB = delegateNames.get(1);
                        sse = """
                                data: {"id":"coord-1","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"tc-a","type":"function","function":{"name":"%s","arguments":"{\\"task\\":\\"汇总北片区数据\\"}"}},{"index":1,"id":"tc-b","type":"function","function":{"name":"%s","arguments":"{\\"task\\":\\"核对接口状态\\"}"}}]},"finish_reason":"tool_calls"}]}

                                data: {"id":"coord-1","choices":[],"usage":{"prompt_tokens":40,"completion_tokens":20,"total_tokens":60}}

                                data: [DONE]

                                """.formatted(toolA, toolB);
                    } else {
                        sse = """
                                data: {"id":"coord-2","choices":[{"index":0,"delta":{"role":"assistant","content":"综合报告：已整合专家 A 与专家 B 的结果。"},"finish_reason":"stop"}]}

                                data: {"id":"coord-2","choices":[],"usage":{"prompt_tokens":80,"completion_tokens":15,"total_tokens":95}}

                                data: [DONE]

                                """;
                    }
                } else {
                    specialistModelHits.incrementAndGet();
                    String lastUser = messages.get(messages.size() - 1).path("content").asText();
                    String reply = lastUser.contains("北片区") ? "专家A结果：北片区 420 吨" : "专家B结果：接口状态正常";
                    sse = """
                            data: {"id":"spec-1","choices":[{"index":0,"delta":{"role":"assistant","content":"%s"},"finish_reason":"stop"}]}

                            data: {"id":"spec-1","choices":[],"usage":{"prompt_tokens":20,"completion_tokens":10,"total_tokens":30}}

                            data: [DONE]

                            """.formatted(reply);
                }
                byte[] body = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        mockOpenAi.start();

        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=", "--agenthub.model-api-key=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:subagent-delegation-" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var jdbc = context.getBean(JdbcTemplate.class);

            // 验证 Flyway V007 已执行
            Integer v7Count = jdbc.queryForObject(
                    "SELECT COUNT(1) FROM \"flyway_schema_history\" WHERE \"version\" = '007' AND \"success\" = TRUE",
                    Integer.class);
            assertEquals(1, v7Count);

            String baseUrl = "http://127.0.0.1:" + mockOpenAi.getAddress().getPort();
            String coordProfileId = call(api, "POST", "model-settings/profiles", Map.of(
                    "name", "总控强模型", "mode", "OPENAI", "modelName", "coordinator-model",
                    "baseUrl", baseUrl, "completionsPath", "/v1/chat/completions",
                    "apiKey", "coord-key-1234", "activate", false), 201).path("id").asText();
            String specProfileId = call(api, "POST", "model-settings/profiles", Map.of(
                    "name", "专家快模型", "mode", "OPENAI", "modelName", "specialist-model",
                    "baseUrl", baseUrl, "completionsPath", "/v1/chat/completions",
                    "apiKey", "spec-key-1234", "activate", false), 201).path("id").asText();

            String specAId = call(api, "POST", "agents", Map.of(
                    "name", "北片区专家", "description", "负责北片区数据汇总",
                    "instructions", "回答北片区产量问题", "releaseId", "production-report-v1",
                    "capabilityIds", List.of(), "modelProfileId", specProfileId), 201).path("id").asText();
            String specBId = call(api, "POST", "agents", Map.of(
                    "name", "接口专家", "description", "负责核对接口状态",
                    "instructions", "回答接口状态问题", "releaseId", "production-report-v1",
                    "capabilityIds", List.of(), "modelProfileId", specProfileId), 201).path("id").asText();

            // 创建总控挂接两位专家
            String coordId = call(api, "POST", "agents", Map.of(
                    "name", "测试总控", "description", "统一调度两位专家",
                    "instructions", "按需并发委派两位专家", "releaseId", "production-report-v1",
                    "capabilityIds", List.of(), "modelProfileId", coordProfileId,
                    "subAgentIds", List.of(specAId, specBId)), 201).path("id").asText();

            // 1. 自引用被拒
            call(api, "PUT", "agents/" + specAId, Map.of(
                    "name", "北片区专家", "instructions", "回答问题", "releaseId", "production-report-v1",
                    "capabilityIds", List.of(), "subAgentIds", List.of(specAId)), 400);

            // 2. 环路引用（specA -> coord -> specA）被拒
            var cycleErr = call(api, "PUT", "agents/" + specAId, Map.of(
                    "name", "北片区专家", "instructions", "回答问题", "releaseId", "production-report-v1",
                    "capabilityIds", List.of(), "subAgentIds", List.of(coordId)), 400);
            assertTrue(cycleErr.path("message").asText().contains("循环"), cycleErr::toString);

            // 3. 被引用的专家不能删除
            var delErr = call(api, "DELETE", "agents/" + specAId, null, 400);
            assertTrue(delErr.path("message").asText().contains("测试总控"), delErr::toString);

            // 4. 运行总控：验证并发委派 + 模型分层 + 父子 Run 树
            String parentRunId = call(api, "POST", "runs", Map.of(
                    "agentId", coordId, "task", "汇总北片区数据并核对接口状态"), 202).path("id").asText();
            JsonNode parentRun = awaitRun(api, parentRunId);
            assertEquals("SUCCEEDED", parentRun.path("status").asText(), parentRun::toString);
            assertEquals("coordinator-model", parentRun.path("model").asText());
            assertTrue(parentRun.path("output").asText().contains("综合报告"), parentRun::toString);
            assertEquals(2, coordModelHits.get());
            assertEquals(2, specialistModelHits.get());

            JsonNode childRuns = parentRun.path("childRuns");
            assertEquals(2, childRuns.size(), childRuns::toString);
            for (JsonNode childSummary : childRuns) {
                assertEquals(parentRunId, childSummary.path("parentRunId").asText());
                assertEquals(1, childSummary.path("depth").asInt());
                assertEquals("specialist-model", childSummary.path("model").asText());
                assertEquals("SUCCEEDED", childSummary.path("status").asText());
                assertEquals(30, childSummary.path("totalTokens").asInt());

                JsonNode childDetail = call(api, "GET", "runs/" + childSummary.path("id").asText(), null, 200);
                assertEquals(parentRunId, childDetail.path("parentRunId").asText());
            }

            // 5. 顶层 /api/runs 列表不混入子运行
            JsonNode topRuns = call(api, "GET", "runs?limit=25", null, 200);
            assertEquals(1, topRuns.size(), topRuns::toString);
            assertEquals(parentRunId, topRuns.get(0).path("id").asText());
        } finally {
            mockOpenAi.stop(0);
        }
    }

    @Test
    void demoCoordinatorInvokesBothSpecialistsAndPreservesChart(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=", "--agenthub.model-api-key=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:subagent-demo-" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            String runId = call(api, "POST", "runs", Map.of(
                    "agentId", "enterprise-coordinator-demo",
                    "task", "汇总各采油站产量并查看 ST-001 报表预览"), 202).path("id").asText();
            JsonNode done = awaitRun(api, runId);
            assertEquals("SUCCEEDED", done.path("status").asText(), done::toString);
            assertEquals(2, done.path("childRuns").size(), () -> done.path("childRuns").toString());
            assertTrue(done.path("output").asText().contains("```chart"), () -> done.path("output").asText());
            assertTrue(done.path("output").asText().contains("128.50"), () -> done.path("output").asText());
        }
    }

    private JsonNode awaitRun(URI api, String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            JsonNode run = call(api, "GET", "runs/" + runId, null, 200);
            String status = run.path("status").asText();
            if (!"QUEUED".equals(status) && !"RUNNING".equals(status)) return run;
            Thread.sleep(100);
        }
        fail("Run timed out: " + runId);
        return null;
    }

    private JsonNode call(URI api, String method, String path, Object body, int expected) throws Exception {
        var builder = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(15));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8));
        }
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), () -> method + " " + path + " -> " + response.body());
        return response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body());
    }
}
