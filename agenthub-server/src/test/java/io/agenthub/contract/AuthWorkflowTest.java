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
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

class AuthWorkflowTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void enforcesLoginRbacAndWritesAuditLogs(@TempDir Path workspace) throws Exception {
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
            assertEquals(200, send(anon, api, "GET", "health", null).statusCode());
            assertEquals(401, send(anon, api, "GET", "studio", null).statusCode());

            var adminClient = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(401, send(adminClient, api, "POST", "auth/login",
                    Map.of("username", "admin", "password", "wrong-pass")).statusCode());
            var loginResp = send(adminClient, api, "POST", "auth/login",
                    Map.of("username", "admin", "password", "AdminPass123!"));
            assertEquals(200, loginResp.statusCode());
            String setCookie = loginResp.headers().firstValue("Set-Cookie").orElse("");
            assertTrue(setCookie.contains("HttpOnly"), setCookie);
            assertEquals(200, send(adminClient, api, "GET", "studio", null).statusCode());

            // 创建 BUILDER 和 VIEWER
            assertEquals(201, send(adminClient, api, "POST", "users",
                    Map.of("username", "builder1", "displayName", "构建者", "password", "BuildPass1!", "role", "BUILDER")).statusCode());
            assertEquals(201, send(adminClient, api, "POST", "users",
                    Map.of("username", "viewer1", "displayName", "使用者", "password", "ViewPass1!", "role", "VIEWER")).statusCode());

            // BUILDER 可建技能，不可管用户 / 切模型
            var builderClient = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(200, send(builderClient, api, "POST", "auth/login",
                    Map.of("username", "builder1", "password", "BuildPass1!")).statusCode());
            assertEquals(201, send(builderClient, api, "POST", "skills",
                    Map.of("markdown", "---\nname: role-test\ndescription: 权限测试\n---\n步骤")).statusCode());
            assertEquals(403, send(builderClient, api, "GET", "users", null).statusCode());
            assertEquals(403, send(builderClient, api, "PUT", "model-settings", Map.of("mode", "DEMO")).statusCode());

            // VIEWER 可查看并发起运行，不可创建技能
            var viewerClient = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(200, send(viewerClient, api, "POST", "auth/login",
                    Map.of("username", "viewer1", "password", "ViewPass1!")).statusCode());
            assertEquals(200, send(viewerClient, api, "GET", "studio", null).statusCode());
            var viewerRunResp = send(viewerClient, api, "POST", "runs",
                    Map.of("agentId", "production-demo", "task", "ST-001 报表"));
            assertEquals(202, viewerRunResp.statusCode());
            String viewerRunId = json.readTree(viewerRunResp.body()).path("id").asText();
            assertEquals(403, send(viewerClient, api, "POST", "skills",
                    Map.of("markdown", "---\nname: blocked\ndescription: 无权\n---\n步骤")).statusCode());

            // 预置演示助手的 preview_report 通过本机 HTTP 调用 /api/demo/report，开启登录后也应执行成功
            var viewerCompleted = awaitRun(viewerClient, api, viewerRunId);
            assertEquals("SUCCEEDED", viewerCompleted.path("status").asText(), viewerCompleted::toString);
            assertTrue(viewerCompleted.path("output").asText().contains("128.50"), viewerCompleted::toString);

            // 数据隔离：VIEWER 看不到 ADMIN 发起的运行记录，直接访问返回 403
            var adminRunResp = send(adminClient, api, "POST", "runs",
                    Map.of("agentId", "production-demo", "task", "ST-002 管理员报表"));
            assertEquals(202, adminRunResp.statusCode());
            String adminRunId = json.readTree(adminRunResp.body()).path("id").asText();
            assertEquals(403, send(viewerClient, api, "GET", "runs/" + adminRunId, null).statusCode());
            assertEquals(403, send(viewerClient, api, "GET", "runs/" + adminRunId + "/stream", null).statusCode());
            assertEquals(403, send(viewerClient, api, "POST", "runs/" + adminRunId + "/cancel", null).statusCode());
            assertEquals(403, send(viewerClient, api, "DELETE", "skills/role-test", null).statusCode());
            assertEquals(403, send(viewerClient, api, "DELETE", "releases/production-report-v1", null).statusCode());
            assertEquals(200, send(viewerClient, api, "GET", "runs/" + viewerRunId, null).statusCode());
            var viewerList = send(viewerClient, api, "GET", "runs?limit=25", null);
            assertEquals(200, viewerList.statusCode());
            assertFalse(viewerList.body().contains(adminRunId), viewerList::body);
            assertTrue(viewerList.body().contains(viewerRunId), viewerList::body);
            var viewerStudio = send(viewerClient, api, "GET", "studio", null);
            assertEquals(200, viewerStudio.statusCode());
            assertFalse(viewerStudio.body().contains(adminRunId), viewerStudio::body);

            // 审计日志应记录登录、建用户和越权 DENIED
            var auditResp = send(adminClient, api, "GET", "audit-logs?limit=50", null);
            assertEquals(200, auditResp.statusCode());
            JsonNode logs = json.readTree(auditResp.body());
            assertTrue(logs.toString().contains("DENIED"), logs::toString);
            assertTrue(logs.toString().contains("USER_CREATE"), logs::toString);

            // 登出后原会话失效
            assertEquals(200, send(viewerClient, api, "POST", "auth/logout", null).statusCode());
            assertEquals(401, send(viewerClient, api, "GET", "studio", null).statusCode());
        }
    }

    @Test
    void supportsSelfPasswordChangeAndRateLimiting(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--agenthub.auth.enabled=true",
                "--agenthub.auth.admin-user=admin",
                "--agenthub.auth.admin-password=AdminPass123!",
                "--agenthub.auth.login-max-attempts=3",
                "--agenthub.auth.login-lock-minutes=5",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");

            var admin = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(200, send(admin, api, "POST", "auth/login",
                    Map.of("username", "admin", "password", "AdminPass123!")).statusCode());
            assertEquals(201, send(admin, api, "POST", "users",
                    Map.of("username", "viewer1", "displayName", "使用者", "password", "OldPass123!", "role", "VIEWER")).statusCode());

            var sessionA = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            var sessionB = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(200, send(sessionA, api, "POST", "auth/login",
                    Map.of("username", "viewer1", "password", "OldPass123!")).statusCode());
            assertEquals(200, send(sessionB, api, "POST", "auth/login",
                    Map.of("username", "viewer1", "password", "OldPass123!")).statusCode());

            // 错误当前密码返回 400（避免前端误判会话失效），短密码与相同密码返回 400
            assertEquals(400, send(sessionA, api, "POST", "auth/password",
                    Map.of("currentPassword", "WrongPass!", "newPassword", "NewPass456!")).statusCode());
            assertEquals(400, send(sessionA, api, "POST", "auth/password",
                    Map.of("currentPassword", "OldPass123!", "newPassword", "short")).statusCode());
            assertEquals(400, send(sessionA, api, "POST", "auth/password",
                    Map.of("currentPassword", "OldPass123!", "newPassword", "OldPass123!")).statusCode());

            // 改密成功：保留 sessionA，撤销 sessionB
            assertEquals(200, send(sessionA, api, "POST", "auth/password",
                    Map.of("currentPassword", "OldPass123!", "newPassword", "NewPass456!")).statusCode());
            assertEquals(200, send(sessionA, api, "GET", "studio", null).statusCode());
            assertEquals(401, send(sessionB, api, "GET", "studio", null).statusCode());

            // 旧密码失败，新密码成功
            var fresh = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(401, send(fresh, api, "POST", "auth/login",
                    Map.of("username", "viewer1", "password", "OldPass123!")).statusCode());
            assertEquals(200, send(fresh, api, "POST", "auth/login",
                    Map.of("username", "viewer1", "password", "NewPass456!")).statusCode());

            // 连续失败 3 次后触发 429 限流（即使第 4 次密码正确也拦截），不影响同 IP 其他账号登录
            var attacker = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            for (int i = 0; i < 3; i++) {
                assertEquals(401, send(attacker, api, "POST", "auth/login",
                        Map.of("username", "viewer1", "password", "BadPass" + i + "!")).statusCode());
            }
            var locked = send(attacker, api, "POST", "auth/login",
                    Map.of("username", "viewer1", "password", "NewPass456!"));
            assertEquals(429, locked.statusCode(), locked::body);

            var adminFresh = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(200, send(adminFresh, api, "POST", "auth/login",
                    Map.of("username", "admin", "password", "AdminPass123!")).statusCode());

            var auditLogs = send(adminFresh, api, "GET", "audit-logs?limit=50", null);
            assertEquals(200, auditLogs.statusCode());
            assertTrue(auditLogs.body().contains("PASSWORD_CHANGE"), auditLogs::body);
            assertTrue(auditLogs.body().contains("DENIED"), auditLogs::body);
        }
    }

    @Test
    void disablesDemoSeedingAndDemoEndpointWhenConfigured(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--agenthub.demo.enabled=false",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var client = HttpClient.newHttpClient();
            var studioResp = send(client, api, "GET", "studio", null);
            assertEquals(200, studioResp.statusCode());
            JsonNode studio = json.readTree(studioResp.body());
            assertEquals(0, studio.path("agents").size(), studio::toString);
            assertEquals(0, studio.path("capabilities").size(), studio::toString);
            assertEquals(0, studio.path("drafts").size(), studio::toString);
            assertEquals(0, studio.path("releases").size(), studio::toString);

            var evalsResp = send(client, api, "GET", "evals", null);
            assertEquals(200, evalsResp.statusCode());
            assertEquals(0, json.readTree(evalsResp.body()).size(), evalsResp::body);

            assertEquals(404, send(client, api, "GET", "demo/report?station=ST-001", null).statusCode());
        }
    }

    private JsonNode awaitRun(HttpClient client, URI api, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            var resp = send(client, api, "GET", "runs/" + runId, null);
            assertEquals(200, resp.statusCode(), resp::body);
            var run = json.readTree(resp.body());
            if (!java.util.List.of("QUEUED", "RUNNING").contains(run.path("status").asText())) {
                return run;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("运行未在时限内完成: " + runId);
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
