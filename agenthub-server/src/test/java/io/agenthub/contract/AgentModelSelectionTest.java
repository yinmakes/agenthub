package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.server.AgentHubApplication;
import io.agenthub.server.agent.AgentService;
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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** 验证每个智能体可独立指定已保存的模型配置，不影响全局默认模型，且删除受引用保护、密钥不泄露。 */
class AgentModelSelectionTest {
    private static final String MODEL_KEY = "agent-model-secret-8899";
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void agentUsesItsOwnConfiguredModelProfileWithoutChangingGlobalDefault(@TempDir Path workspace) throws Exception {
        var seenAuth = new AtomicReference<String>();
        var seenModel = new AtomicReference<String>();
        var mockOpenAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockOpenAi.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                JsonNode req = json.readTree(exchange.getRequestBody());
                seenModel.set(req.path("model").asText());
                byte[] body = """
                        {
                          "id": "chatcmpl-test-1",
                          "choices": [
                            {
                              "message": { "role": "assistant", "content": "AGENT_SPECIFIC_MODEL_OK" },
                              "finish_reason": "stop"
                            }
                          ],
                          "usage": { "prompt_tokens": 12, "completion_tokens": 6, "total_tokens": 18 }
                        }
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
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
                "--spring.datasource.url=jdbc:h2:mem:agent-model-" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var jdbc = context.getBean(JdbcTemplate.class);
            String baseUrl = "http://127.0.0.1:" + mockOpenAi.getAddress().getPort();

            // 1. 新增模型配置但不设为全局默认
            var profileResp = send(api, "POST", "model-settings/profiles", Map.of(
                    "name", "专用模型",
                    "mode", "OPENAI",
                    "modelName", "custom-agent-model",
                    "baseUrl", baseUrl,
                    "completionsPath", "/v1/chat/completions",
                    "apiKey", MODEL_KEY,
                    "activate", false));
            assertEquals(201, profileResp.statusCode(), profileResp::body);
            assertFalse(profileResp.body().contains(MODEL_KEY));
            String profileId = json.readTree(profileResp.body()).path("id").asText();

            // 全局默认仍为 DEMO，/api/studio 返回 modelProfiles
            var studio = call(api, "GET", "studio", null, 200);
            assertEquals("DEMO", studio.path("mode").asText());
            assertEquals(1, studio.path("modelProfiles").size());
            assertFalse(studio.toString().contains(MODEL_KEY));

            // 2. 指定不存在的 modelProfileId 被拒
            var missing = call(api, "POST", "agents", Map.of(
                    "name", "无效模型智能体", "instructions", "测试",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of(),
                    "modelProfileId", "not-exists"), 400);
            assertTrue(missing.path("message").asText().contains("不存在"), missing::toString);

            // 3. 创建指定该模型的智能体
            var agent = call(api, "POST", "agents", Map.of(
                    "name", "专用助手", "instructions", "用指定模型回答",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of(),
                    "modelProfileId", profileId), 201);
            String agentId = agent.path("id").asText();
            assertEquals(profileId, agent.path("modelProfileId").asText());

            // 4. 运行该智能体：实际调用 Mock OpenAI 服务且不改变全局默认模型
            var enqueued = call(api, "POST", "runs", Map.of("agentId", agentId, "task", "你好"), 202);
            String runId = enqueued.path("id").asText();
            var completed = awaitRun(api, runId);
            assertEquals("SUCCEEDED", completed.path("status").asText(), completed::toString);
            assertEquals("custom-agent-model", completed.path("model").asText());
            assertTrue(completed.path("output").asText().contains("AGENT_SPECIFIC_MODEL_OK"), completed::toString);
            assertFalse(completed.toString().contains(MODEL_KEY));
            assertEquals("Bearer " + MODEL_KEY, seenAuth.get());
            assertEquals("custom-agent-model", seenModel.get());

            // 检查快照表不含明文 API Key
            String snapshot = jdbc.queryForObject("SELECT payload FROM run_snapshots WHERE run_id = ?", String.class, runId);
            assertNotNull(snapshot);
            assertFalse(snapshot.contains(MODEL_KEY), "run_snapshots 不得保存明文 API Key");

            // 全局默认模型依然是 DEMO
            assertEquals("DEMO", call(api, "GET", "model-settings", null, 200).path("mode").asText());

            // 5. 仍被智能体指定的模型配置不可删除
            var blocked = call(api, "DELETE", "model-settings/profiles/" + profileId, null, 400);
            assertTrue(blocked.path("message").asText().contains("专用助手"), blocked::toString);

            // 解除绑定后可正常删除
            var unbound = call(api, "PUT", "agents/" + agentId, Map.of(
                    "name", "专用助手", "instructions", "改回跟随全局默认",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of(),
                    "modelProfileId", ""), 200);
            assertEquals("", unbound.path("modelProfileId").asText());
            assertEquals(204, send(api, "DELETE", "model-settings/profiles/" + profileId, null).statusCode());

            // 6. 旧格式 Agent（无 modelProfileId 字段）兼容读取为空串
            jdbc.update("INSERT INTO catalog (kind, id, payload, modified_at) VALUES (?, ?, ?, ?)",
                    "agent", "legacy-no-model",
                    "{\"id\":\"legacy-no-model\",\"name\":\"旧智能体\",\"instructions\":\"兼容测试\",\"releaseId\":\"production-report-v1\",\"capabilityIds\":[]}",
                    1L);
            assertEquals("", context.getBean(AgentService.class).require("legacy-no-model").modelProfileId());
        } finally {
            mockOpenAi.stop(0);
        }
    }

    private JsonNode awaitRun(URI api, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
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
        var response = send(api, method, path, body);
        assertEquals(expected, response.statusCode(), () -> method + " " + path + " -> " + response.body());
        return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
    }

    private HttpResponse<String> send(URI api, String method, String path, Object body) throws Exception {
        var builder = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(10));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
