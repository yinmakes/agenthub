package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.server.AgentHubApplication;
import java.net.CookieManager;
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

class OpenApiKeyTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void enforcesApiKeyScopeAndInvokesAgentsViaNativeAndOpenAiEndpoints(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--agenthub.auth.enabled=true",
                "--agenthub.auth.admin-user=admin",
                "--agenthub.auth.admin-password=AdminPass123!",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var anon = HttpClient.newHttpClient();

            // 1. 缺少或无效 API Key 访问 /api/v1/** 均返回 401
            assertEquals(401, send(anon, api, "GET", "v1/agents", null, Map.of()).statusCode());
            assertEquals(401, send(anon, api, "GET", "v1/models", null,
                    Map.of("Authorization", "Bearer ahk_invalid")).statusCode());
            assertEquals(401, send(anon, api, "POST", "v1/chat/completions",
                    Map.of("model", "production-demo", "messages", List.of(Map.of("role", "user", "content", "ST-001"))),
                    Map.of("X-API-Key", "ahk_invalid")).statusCode());

            var admin = login(api, "admin", "AdminPass123!");
            String builderId = createUser(admin, api, "builder1", "BuildPass1!", "BUILDER");
            String viewerId = createUser(admin, api, "viewer1", "ViewPass1!", "VIEWER");
            assertNotNull(builderId);

            var builder = login(api, "builder1", "BuildPass1!");
            var viewer = login(api, "viewer1", "ViewPass1!");

            // builder1 创建 1 个私有智能体和 1 个仅授权给 viewer1 的智能体
            var privResp = send(builder, api, "POST", "agents", Map.of(
                    "name", "Builder 私有智能体",
                    "instructions", "仅 builder1 可用",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of("production_by_station"),
                    "visibility", "PRIVATE"), Map.of());
            assertEquals(201, privResp.statusCode(), privResp::body);
            String privateAgentId = json.readTree(privResp.body()).path("id").asText();

            var restrictedResp = send(builder, api, "POST", "agents", Map.of(
                    "name", "Viewer 授权报表助手",
                    "instructions", "根据授权工具回答产量",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of("production_by_station", "preview_report"),
                    "visibility", "RESTRICTED",
                    "allowedUserIds", List.of(viewerId),
                    "allowedRoles", List.of()), Map.of());
            assertEquals(201, restrictedResp.statusCode(), restrictedResp::body);
            String restrictedAgentId = json.readTree(restrictedResp.body()).path("id").asText();

            // viewer1 创建受限 scopedKey 与不限范围 allKey
            var scopedCreatedResp = send(viewer, api, "POST", "api-keys", Map.of(
                    "name", "仅限授权助手",
                    "allowedAgentIds", List.of(restrictedAgentId),
                    "expiresInDays", 30), Map.of());
            assertEquals(201, scopedCreatedResp.statusCode(), scopedCreatedResp::body);
            JsonNode scopedCreated = json.readTree(scopedCreatedResp.body());
            String scopedKeyId = scopedCreated.path("key").path("id").asText();
            String scopedSecret = scopedCreated.path("secretKey").asText();
            assertTrue(scopedSecret.startsWith("ahk_"), scopedSecret);
            assertFalse(scopedCreated.path("key").toString().contains(scopedSecret));

            var allCreatedResp = send(viewer, api, "POST", "api-keys", Map.of(
                    "name", "全部可用智能体"), Map.of());
            assertEquals(201, allCreatedResp.statusCode(), allCreatedResp::body);
            String allSecret = json.readTree(allCreatedResp.body()).path("secretKey").asText();

            // 2. API Key 不能用于控制台 /api/** 接口
            assertEquals(401, send(anon, api, "GET", "users", null,
                    Map.of("Authorization", "Bearer " + allSecret)).statusCode());

            // 3. scopedKey 仅能看到并调用 restrictedAgentId
            var scopedModels = send(anon, api, "GET", "v1/models", null,
                    Map.of("Authorization", "Bearer " + scopedSecret));
            assertEquals(200, scopedModels.statusCode(), scopedModels::body);
            JsonNode modelList = json.readTree(scopedModels.body()).path("data");
            assertEquals(1, modelList.size(), scopedModels::body);
            assertEquals(restrictedAgentId, modelList.get(0).path("id").asText());

            var scopedAgents = send(anon, api, "GET", "v1/agents", null,
                    Map.of("X-API-Key", scopedSecret));
            assertEquals(200, scopedAgents.statusCode(), scopedAgents::body);
            assertEquals(1, json.readTree(scopedAgents.body()).size(), scopedAgents::body);

            // 越权调用未绑定到 Key 的智能体返回 403
            assertEquals(403, send(anon, api, "POST", "v1/agents/production-demo/invoke",
                    Map.of("input", "ST-001"), Map.of("X-API-Key", scopedSecret)).statusCode());

            // 4. 原生调用（同步）
            var invokeResp = send(anon, api, "POST", "v1/agents/" + restrictedAgentId + "/invoke",
                    Map.of("input", "查询 ST-001 产量", "stream", false),
                    Map.of("X-API-Key", scopedSecret));
            assertEquals(200, invokeResp.statusCode(), invokeResp::body);
            JsonNode invoked = json.readTree(invokeResp.body());
            assertEquals("SUCCEEDED", invoked.path("status").asText(), invokeResp::body);
            assertTrue(invoked.path("output").asText().contains("128.50"), invokeResp::body);
            assertTrue(invoked.path("trace").size() > 0, invokeResp::body);
            String runId = invoked.path("runId").asText();

            // 查询运行结果
            assertEquals(200, send(anon, api, "GET", "v1/runs/" + runId, null,
                    Map.of("Authorization", "Bearer " + scopedSecret)).statusCode());

            // 5. OpenAI 兼容调用（同步）
            var chatResp = send(anon, api, "POST", "v1/chat/completions", Map.of(
                    "model", restrictedAgentId,
                    "stream", false,
                    "messages", List.of(Map.of("role", "user", "content", "生成 ST-001 报表"))),
                    Map.of("Authorization", "Bearer " + scopedSecret));
            assertEquals(200, chatResp.statusCode(), chatResp::body);
            JsonNode chatJson = json.readTree(chatResp.body());
            assertEquals("chat.completion", chatJson.path("object").asText());
            assertTrue(chatJson.path("choices").get(0).path("message").path("content").asText().contains("128.50"),
                    chatResp::body);

            // 6. OpenAI 兼容调用（SSE 流式）
            var streamResp = send(anon, api, "POST", "v1/chat/completions", Map.of(
                    "model", restrictedAgentId,
                    "stream", true,
                    "messages", List.of(Map.of("role", "user", "content", "流式查询 ST-001"))),
                    Map.of("Authorization", "Bearer " + scopedSecret));
            assertEquals(200, streamResp.statusCode(), streamResp::body);
            String contentType = streamResp.headers().firstValue("Content-Type").orElse("");
            assertTrue(contentType.contains("text/event-stream"), contentType);
            assertTrue(streamResp.body().contains("chat.completion.chunk"), streamResp::body);
            assertTrue(streamResp.body().contains("data:[DONE]") || streamResp.body().contains("data: [DONE]"),
                    streamResp::body);

            // 7. allKey 可调用共享 production-demo，但不可调用 builder 的 PRIVATE 智能体
            assertEquals(403, send(anon, api, "POST", "v1/agents/" + privateAgentId + "/invoke",
                    Map.of("input", "越权"), Map.of("X-API-Key", allSecret)).statusCode());
            assertEquals(200, send(anon, api, "POST", "v1/agents/production-demo/invoke",
                    Map.of("input", "ST-001"), Map.of("X-API-Key", allSecret)).statusCode());

            // 8. 撤销 viewer1 对 restrictedAgentId 的授权后，scopedKey 立即 403
            assertEquals(200, send(builder, api, "PUT", "agents/" + restrictedAgentId, Map.of(
                    "name", "Viewer 授权报表助手",
                    "instructions", "已撤销授权",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of("production_by_station", "preview_report"),
                    "visibility", "RESTRICTED",
                    "allowedUserIds", List.of(),
                    "allowedRoles", List.of()), Map.of()).statusCode());
            assertEquals(403, send(anon, api, "POST", "v1/agents/" + restrictedAgentId + "/invoke",
                    Map.of("input", "撤销后调用"), Map.of("X-API-Key", scopedSecret)).statusCode());

            // 9. API Key 归属隔离与停用/删除
            assertEquals(403, send(builder, api, "PUT", "api-keys/" + scopedKeyId,
                    Map.of("name", "篡改", "enabled", false), Map.of()).statusCode());
            assertEquals(403, send(builder, api, "DELETE", "api-keys/" + scopedKeyId, null, Map.of()).statusCode());

            assertEquals(200, send(viewer, api, "PUT", "api-keys/" + scopedKeyId,
                    Map.of("name", "仅限授权助手", "enabled", false), Map.of()).statusCode());
            assertEquals(401, send(anon, api, "GET", "v1/agents", null,
                    Map.of("X-API-Key", scopedSecret)).statusCode());

            assertEquals(204, send(admin, api, "DELETE", "api-keys/" + scopedKeyId, null, Map.of()).statusCode());

            // 10. 停用用户后，该用户的 API Key 立即失效（401）
            assertEquals(200, send(admin, api, "PUT", "users/" + viewerId,
                    Map.of("displayName", "viewer1", "role", "VIEWER", "enabled", false, "password", ""),
                    Map.of()).statusCode());
            assertEquals(401, send(anon, api, "GET", "v1/agents", null,
                    Map.of("Authorization", "Bearer " + allSecret)).statusCode());
        }
    }

    @Test
    void requiresApiKeyEvenWhenConsoleAuthDisabled(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--agenthub.auth.enabled=false",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var client = HttpClient.newHttpClient();

            assertEquals(401, send(client, api, "GET", "v1/agents", null, Map.of()).statusCode());

            var createdResp = send(client, api, "POST", "api-keys",
                    Map.of("name", "本机集成密钥"), Map.of());
            assertEquals(201, createdResp.statusCode(), createdResp::body);
            String secret = json.readTree(createdResp.body()).path("secretKey").asText();

            var resp = send(client, api, "POST", "v1/chat/completions", Map.of(
                    "model", "production-demo",
                    "messages", List.of(Map.of("role", "user", "content", "ST-001"))),
                    Map.of("X-API-Key", secret));
            assertEquals(200, resp.statusCode(), resp::body);
            assertTrue(resp.body().contains("128.50"), resp::body);
        }
    }

    private HttpClient login(URI api, String username, String password) throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        var resp = send(client, api, "POST", "auth/login",
                Map.of("username", username, "password", password), Map.of());
        assertEquals(200, resp.statusCode(), resp::body);
        return client;
    }

    private String createUser(HttpClient admin, URI api, String username, String password, String role) throws Exception {
        var resp = send(admin, api, "POST", "users", Map.of(
                "username", username, "displayName", username, "password", password, "role", role), Map.of());
        assertEquals(201, resp.statusCode(), resp::body);
        return json.readTree(resp.body()).path("id").asText();
    }

    private HttpResponse<String> send(HttpClient client, URI api, String method, String path,
                                      Object body, Map<String, String> headers) throws Exception {
        var builder = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        headers.forEach(builder::header);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
