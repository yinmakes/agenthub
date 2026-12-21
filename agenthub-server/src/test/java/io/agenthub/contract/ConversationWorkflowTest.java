package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.server.AgentHubApplication;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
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

/** 验证多轮对话（V006 迁移、真实 SSE 流式增量、历史上下文透传、删除保留运行记录及 VIEWER 隔离）。 */
class ConversationWorkflowTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void streamsMultiTurnChatPassesHistoryAndRetainsRunsOnDelete(@TempDir Path workspace) throws Exception {
        var recordedMessages = Collections.synchronizedList(new ArrayList<JsonNode>());
        var callCounter = new AtomicInteger(0);
        var mockOpenAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockOpenAi.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                JsonNode req = JSON.readTree(exchange.getRequestBody());
                recordedMessages.add(req.path("messages"));
                int turn = callCounter.incrementAndGet();
                String part1 = turn == 1 ? "ST-001 " : "已结合上文：";
                String part2 = turn == 1 ? "总产量为 820 吨。" : "它的趋势稳步上升。";
                String sse = """
                        data: {"id":"chat-turn-%d","choices":[{"index":0,"delta":{"role":"assistant","content":"%s"}}]}

                        data: {"id":"chat-turn-%d","choices":[{"index":0,"delta":{"content":"%s"},"finish_reason":"stop"}]}

                        data: {"id":"chat-turn-%d","choices":[],"usage":{"prompt_tokens":30,"completion_tokens":10,"total_tokens":40}}

                        data: [DONE]

                        """.formatted(turn, part1, turn, part2, turn);
                byte[] body = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                var out = exchange.getResponseBody();
                int split = sse.indexOf("\n\n") + 2;
                out.write(sse.substring(0, split).getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    Thread.sleep(25);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                out.write(sse.substring(split).getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        mockOpenAi.start();

        var http = HttpClient.newHttpClient();
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=", "--agenthub.model-api-key=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:conv-workflow-" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var jdbc = context.getBean(JdbcTemplate.class);

            // 验证 Flyway 已执行 V006
            Integer v6Count = jdbc.queryForObject(
                    "SELECT COUNT(1) FROM \"flyway_schema_history\" WHERE \"version\" = '006' AND \"success\" = TRUE",
                    Integer.class);
            assertEquals(1, v6Count);

            // 配置专用模型与测试智能体
            String baseUrl = "http://127.0.0.1:" + mockOpenAi.getAddress().getPort();
            JsonNode profile = call(http, api, "POST", "model-settings/profiles", Map.of(
                    "name", "流式测试模型",
                    "mode", "OPENAI",
                    "modelName", "mock-stream-model",
                    "baseUrl", baseUrl,
                    "completionsPath", "/v1/chat/completions",
                    "apiKey", "test-stream-secret-1234",
                    "activate", false), 201);
            JsonNode agent = call(http, api, "POST", "agents", Map.of(
                    "name", "多轮对话测试助手",
                    "instructions", "你是测试助手，直接基于上下文回答。",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of(),
                    "modelProfileId", profile.path("id").asText()), 201);
            String agentId = agent.path("id").asText();

            // 1. 创建对话
            JsonNode conv = call(http, api, "POST", "conversations", Map.of("agentId", agentId), 201);
            String convId = conv.path("id").asText();
            assertEquals("新对话", conv.path("title").asText());

            // 2. 第一轮问答 + 验证 SSE 流式 delta/done
            JsonNode turn1 = call(http, api, "POST", "conversations/" + convId + "/messages",
                    Map.of("message", "查询 ST-001 的总产量"), 202);
            String run1Id = turn1.path("id").asText();
            assertEquals(convId, turn1.path("conversationId").asText());

            String sseBody = sendRaw(http, api, "GET", "runs/" + run1Id + "/stream", null).body();
            assertTrue(sseBody.contains("event:done") || sseBody.contains("event: done"), () -> "SSE: " + sseBody);
            assertTrue(sseBody.contains("ST-001") && sseBody.contains("820"), () -> "SSE: " + sseBody);

            JsonNode done1 = awaitRun(http, api, run1Id);
            assertEquals("SUCCEEDED", done1.path("status").asText(), done1::toString);
            assertEquals("ST-001 总产量为 820 吨。", done1.path("output").asText());
            assertEquals(40, done1.path("totalTokens").asInt());

            // 3. 第二轮追问：校验上文已透传给模型
            JsonNode turn2 = call(http, api, "POST", "conversations/" + convId + "/messages",
                    Map.of("message", "那它的趋势怎么样？"), 202);
            String run2Id = turn2.path("id").asText();
            JsonNode done2 = awaitRun(http, api, run2Id);
            assertEquals("SUCCEEDED", done2.path("status").asText(), done2::toString);
            assertEquals("已结合上文：它的趋势稳步上升。", done2.path("output").asText());

            assertEquals(2, recordedMessages.size());
            JsonNode turn2Messages = recordedMessages.get(1);
            assertTrue(turn2Messages.toString().contains("查询 ST-001 的总产量"), turn2Messages::toString);
            assertTrue(turn2Messages.toString().contains("ST-001 总产量为 820 吨。"), turn2Messages::toString);
            assertTrue(turn2Messages.toString().contains("那它的趋势怎么样？"), turn2Messages::toString);

            // 4. 查询详情：标题自动更新且两轮顺序正确
            JsonNode detail = call(http, api, "GET", "conversations/" + convId, null, 200);
            assertEquals("查询 ST-001 的总产量", detail.path("conversation").path("title").asText());
            assertEquals(2, detail.path("turns").size());
            assertEquals(run1Id, detail.path("turns").get(0).path("id").asText());
            assertEquals(run2Id, detail.path("turns").get(1).path("id").asText());

            // 5. 删除对话：对话返回 404，但历史运行记录仍可查到
            HttpResponse<String> deleted = sendRaw(http, api, "DELETE", "conversations/" + convId, null);
            assertEquals(204, deleted.statusCode(), deleted::body);
            assertEquals(404, sendRaw(http, api, "GET", "conversations/" + convId, null).statusCode());
            assertEquals(200, sendRaw(http, api, "GET", "runs/" + run1Id, null).statusCode());
        } finally {
            mockOpenAi.stop(0);
        }
    }

    @Test
    void enforcesViewerConversationIsolation(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=", "--agenthub.model-api-key=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--agenthub.auth.enabled=true",
                "--agenthub.auth.admin-user=admin",
                "--agenthub.auth.admin-password=AdminPassword123",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:conv-rbac-" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var adminClient = clientWithCookies();
            var aliceClient = clientWithCookies();
            var bobClient = clientWithCookies();

            call(adminClient, api, "POST", "auth/login", Map.of("username", "admin", "password", "AdminPassword123"), 200);
            call(adminClient, api, "POST", "users", Map.of(
                    "username", "alice", "displayName", "Alice", "role", "VIEWER", "password", "AlicePass123"), 201);
            call(adminClient, api, "POST", "users", Map.of(
                    "username", "bob", "displayName", "Bob", "role", "VIEWER", "password", "BobPass12345"), 201);

            call(aliceClient, api, "POST", "auth/login", Map.of("username", "alice", "password", "AlicePass123"), 200);
            call(bobClient, api, "POST", "auth/login", Map.of("username", "bob", "password", "BobPass12345"), 200);

            JsonNode aliceConv = call(aliceClient, api, "POST", "conversations", Map.of("agentId", "data-qa-charts-demo"), 201);
            String convId = aliceConv.path("id").asText();

            // Bob 不可查看、发消息、重命名或删除 Alice 的对话
            assertEquals(403, sendRaw(bobClient, api, "GET", "conversations/" + convId, null).statusCode());
            assertEquals(403, sendRaw(bobClient, api, "POST", "conversations/" + convId + "/messages",
                    Map.of("message", "越权提问")).statusCode());
            assertEquals(403, sendRaw(bobClient, api, "PATCH", "conversations/" + convId,
                    Map.of("title", "越权改名")).statusCode());
            assertEquals(403, sendRaw(bobClient, api, "DELETE", "conversations/" + convId, null).statusCode());

            // Bob 的列表里看不到 Alice 的对话
            JsonNode bobList = call(bobClient, api, "GET", "conversations", null, 200);
            assertEquals(0, bobList.size());

            // Alice 可以正常管理并删除自己的对话
            JsonNode aliceList = call(aliceClient, api, "GET", "conversations", null, 200);
            assertEquals(1, aliceList.size());
            assertEquals(204, sendRaw(aliceClient, api, "DELETE", "conversations/" + convId, null).statusCode());
        }
    }

    private static HttpClient clientWithCookies() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    }

    private static JsonNode awaitRun(HttpClient http, URI api, String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            JsonNode run = call(http, api, "GET", "runs/" + runId, null, 200);
            String status = run.path("status").asText();
            if (!"QUEUED".equals(status) && !"RUNNING".equals(status)) return run;
            Thread.sleep(100);
        }
        fail("Run timed out: " + runId);
        return null;
    }

    private static JsonNode call(HttpClient http, URI api, String method, String path, Object body, int expected)
            throws Exception {
        HttpResponse<String> response = sendRaw(http, api, method, path, body);
        assertEquals(expected, response.statusCode(), () -> method + " " + path + " -> " + response.body());
        return response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body());
    }

    private static HttpResponse<String> sendRaw(HttpClient http, URI api, String method, String path, Object body)
            throws Exception {
        var builder = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(15));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
