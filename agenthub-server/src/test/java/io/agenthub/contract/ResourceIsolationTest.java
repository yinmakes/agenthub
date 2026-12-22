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

class ResourceIsolationTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void enforcesOwnershipVisibilityAndAgentAccessGrants(@TempDir Path workspace) throws Exception {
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
            int port = context.getWebServer().getPort();

            var admin = login(api, "admin", "AdminPass123!");
            String builderAId = createUser(admin, api, "builderA", "BuildPass1!", "BUILDER");
            String builderBId = createUser(admin, api, "builderB", "BuildPass1!", "BUILDER");
            String viewer1Id = createUser(admin, api, "viewer1", "ViewPass1!", "VIEWER");
            String viewer2Id = createUser(admin, api, "viewer2", "ViewPass1!", "VIEWER");
            assertNotNull(builderAId);
            assertNotNull(builderBId);

            var builderA = login(api, "builderA", "BuildPass1!");
            var builderB = login(api, "builderB", "BuildPass1!");
            var viewer1 = login(api, "viewer1", "ViewPass1!");
            var viewer2 = login(api, "viewer2", "ViewPass1!");

            // 1. 能力归属与可见性（开启登录默认 PRIVATE）
            var capResp = send(builderA, api, "POST", "capabilities", Map.of(
                    "id", "priv_http_a",
                    "description", "A 的私有接口",
                    "kind", "HTTP",
                    "source", "external",
                    "operation", "/api/health",
                    "http", Map.of("method", "GET", "baseUrl", "http://127.0.0.1:" + port, "auth", "bearer"),
                    "secret", "secret-token-a"));
            assertEquals(201, capResp.statusCode(), capResp::body);
            JsonNode capA = json.readTree(capResp.body());
            assertEquals("PRIVATE", capA.path("visibility").asText());
            assertEquals(builderAId, capA.path("ownerId").asText());

            assertFalse(send(builderB, api, "GET", "studio", null).body().contains("priv_http_a"));
            assertEquals(403, send(builderB, api, "POST", "capabilities/check", Map.of(
                    "id", "priv_http_a",
                    "description", "probe",
                    "kind", "HTTP",
                    "source", "external",
                    "operation", "/api/health",
                    "http", Map.of("method", "GET", "baseUrl", "http://127.0.0.1:" + port, "auth", "bearer"))).statusCode());

            // 2. 技能归属与可见性（默认 PRIVATE -> SHARED 同步到发布版本）
            String skillMd = "---\nname: skill-a\ndescription: A 的技能\n---\n按步骤执行。";
            var skillResp = send(builderA, api, "POST", "skills", Map.of("markdown", skillMd));
            assertEquals(201, skillResp.statusCode(), skillResp::body);
            assertEquals("PRIVATE", json.readTree(skillResp.body()).path("visibility").asText());

            var relResp = send(builderA, api, "POST", "skills/skill-a/publish", null);
            assertEquals(201, relResp.statusCode(), relResp::body);
            String relAId = json.readTree(relResp.body()).path("id").asText();
            assertEquals("PRIVATE", json.readTree(relResp.body()).path("visibility").asText());

            assertEquals(403, send(builderB, api, "GET", "skills/skill-a", null).statusCode());
            assertEquals(403, send(builderB, api, "GET", "releases/" + relAId, null).statusCode());
            assertEquals(403, send(builderB, api, "POST", "agents", Map.of(
                    "name", "B 试图引用私有资源",
                    "instructions", "测试",
                    "releaseId", relAId,
                    "capabilityIds", List.of("priv_http_a"))).statusCode());

            // A 设为 SHARED 后，B 可读取并绑定，但仍不可修改/删除
            assertEquals(200, send(builderA, api, "PUT", "capabilities/priv_http_a", Map.of(
                    "id", "priv_http_a",
                    "description", "A 共享的接口",
                    "kind", "HTTP",
                    "source", "external",
                    "operation", "/api/health",
                    "visibility", "SHARED",
                    "http", Map.of("method", "GET", "baseUrl", "http://127.0.0.1:" + port, "auth", "bearer"))).statusCode());
            assertEquals(200, send(builderA, api, "PUT", "skills/skill-a", Map.of(
                    "markdown", skillMd,
                    "visibility", "SHARED")).statusCode());
            assertEquals(200, send(builderB, api, "GET", "releases/" + relAId, null).statusCode());
            assertEquals(403, send(builderB, api, "PUT", "skills/skill-a", Map.of("markdown", skillMd)).statusCode());
            assertEquals(403, send(builderB, api, "DELETE", "capabilities/priv_http_a", null).statusCode());

            // B 绑定 A 共享的技能版本与能力
            var agentBResp = send(builderB, api, "POST", "agents", Map.of(
                    "name", "B 的共享消费助手",
                    "instructions", "回答问题",
                    "releaseId", relAId,
                    "capabilityIds", List.of("priv_http_a")));
            assertEquals(201, agentBResp.statusCode(), agentBResp::body);
            String agentBId = json.readTree(agentBResp.body()).path("id").asText();

            // A 试图将已被 B 引用的能力/技能收紧为 PRIVATE -> 400
            assertEquals(400, send(builderA, api, "PUT", "capabilities/priv_http_a", Map.of(
                    "id", "priv_http_a",
                    "description", "A 共享的接口",
                    "kind", "HTTP",
                    "source", "external",
                    "operation", "/api/health",
                    "visibility", "PRIVATE",
                    "http", Map.of("method", "GET", "baseUrl", "http://127.0.0.1:" + port, "auth", "bearer"))).statusCode());
            assertEquals(400, send(builderA, api, "PUT", "skills/skill-a", Map.of(
                    "markdown", skillMd,
                    "visibility", "PRIVATE")).statusCode());

            // 3. 智能体可见性与指定授权（RESTRICTED：按用户 / 按角色）
            var agentAResp = send(builderA, api, "POST", "agents", Map.of(
                    "name", "A 的私有助手",
                    "instructions", "仅 A 可用",
                    "releaseId", relAId,
                    "capabilityIds", List.of()));
            assertEquals(201, agentAResp.statusCode(), agentAResp::body);
            String agentAId = json.readTree(agentAResp.body()).path("id").asText();
            assertEquals("PRIVATE", json.readTree(agentAResp.body()).path("visibility").asText());

            assertFalse(send(builderB, api, "GET", "studio", null).body().contains(agentAId));
            assertEquals(403, send(viewer1, api, "POST", "runs", Map.of(
                    "agentId", agentAId, "task", "越权运行")).statusCode());
            assertEquals(403, send(viewer1, api, "POST", "conversations", Map.of(
                    "agentId", agentAId, "title", "越权对话")).statusCode());

            // 授权给 viewer1
            assertEquals(200, send(builderA, api, "PUT", "agents/" + agentAId, Map.of(
                    "name", "A 的授权助手",
                    "instructions", "仅指定成员可用",
                    "releaseId", relAId,
                    "capabilityIds", List.of(),
                    "visibility", "RESTRICTED",
                    "allowedUserIds", List.of(viewer1Id),
                    "allowedRoles", List.of())).statusCode());
            assertTrue(send(viewer1, api, "GET", "studio", null).body().contains(agentAId));
            assertFalse(send(viewer2, api, "GET", "studio", null).body().contains(agentAId));
            assertFalse(send(builderB, api, "GET", "studio", null).body().contains(agentAId));

            var v1ConvResp = send(viewer1, api, "POST", "conversations", Map.of("agentId", agentAId, "title", "获授权对话"));
            assertEquals(201, v1ConvResp.statusCode(), v1ConvResp::body);
            String v1ConvId = json.readTree(v1ConvResp.body()).path("id").asText();

            // 撤销 viewer1 授权后，继续在已有对话发消息应立即返回 403
            assertEquals(200, send(builderA, api, "PUT", "agents/" + agentAId, Map.of(
                    "name", "A 的授权助手",
                    "instructions", "仅指定成员可用",
                    "releaseId", relAId,
                    "capabilityIds", List.of(),
                    "visibility", "RESTRICTED",
                    "allowedUserIds", List.of(),
                    "allowedRoles", List.of())).statusCode());
            assertEquals(403, send(viewer1, api, "POST", "conversations/" + v1ConvId + "/messages",
                    Map.of("message", "撤销后继续发问")).statusCode());

            // 改为按角色 VIEWER 授权：viewer1/viewer2 可见，builderB 不可见
            assertEquals(200, send(builderA, api, "PUT", "agents/" + agentAId, Map.of(
                    "name", "A 的角色授权助手",
                    "instructions", "仅 VIEWER 可用",
                    "releaseId", relAId,
                    "capabilityIds", List.of(),
                    "visibility", "RESTRICTED",
                    "allowedUserIds", List.of(),
                    "allowedRoles", List.of("VIEWER"))).statusCode());
            assertTrue(send(viewer1, api, "GET", "studio", null).body().contains(agentAId));
            assertTrue(send(viewer2, api, "GET", "studio", null).body().contains(agentAId));
            assertFalse(send(builderB, api, "GET", "studio", null).body().contains(agentAId));

            // 4. VIEWER 禁止试跑技能草稿
            assertEquals(403, send(viewer1, api, "POST", "runs", Map.of(
                    "agentId", agentAId,
                    "task", "试图草稿试跑",
                    "draftName", "skill-a")).statusCode());

            // 5. 全角色个人对话隔离：builderA 的对话对 builderB 和 ADMIN 均为 403
            var aConvResp = send(builderA, api, "POST", "conversations", Map.of(
                    "agentId", agentAId, "title", "A 的私密对话"));
            assertEquals(201, aConvResp.statusCode(), aConvResp::body);
            String aConvId = json.readTree(aConvResp.body()).path("id").asText();
            assertEquals(403, send(builderB, api, "GET", "conversations/" + aConvId, null).statusCode());
            assertEquals(403, send(admin, api, "GET", "conversations/" + aConvId, null).statusCode());
            assertFalse(send(admin, api, "GET", "conversations", null).body().contains(aConvId));

            // 6. ADMIN 仍拥有全局资源管理权
            assertTrue(send(admin, api, "GET", "studio", null).body().contains(agentBId));
            assertEquals(204, send(admin, api, "DELETE", "agents/" + agentBId, null).statusCode());
            assertEquals(204, send(admin, api, "DELETE", "capabilities/priv_http_a", null).statusCode());
        }
    }

    private HttpClient login(URI api, String username, String password) throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        var resp = send(client, api, "POST", "auth/login", Map.of("username", username, "password", password));
        assertEquals(200, resp.statusCode(), resp::body);
        return client;
    }

    private String createUser(HttpClient admin, URI api, String username, String password, String role) throws Exception {
        var resp = send(admin, api, "POST", "users", Map.of(
                "username", username, "displayName", username, "password", password, "role", role));
        assertEquals(201, resp.statusCode(), resp::body);
        return json.readTree(resp.body()).path("id").asText();
    }

    private HttpResponse<String> send(HttpClient client, URI api, String method, String path, Object body) throws Exception {
        var req = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }
}
