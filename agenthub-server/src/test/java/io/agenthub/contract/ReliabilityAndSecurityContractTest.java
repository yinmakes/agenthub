package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.server.AgentHubApplication;
import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

class ReliabilityAndSecurityContractTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void handlesConcurrentOpenApiTrafficAndBackpressureCleanly(@TempDir Path workspace) throws Exception {
        var llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var llmExecutor = Executors.newFixedThreadPool(8);
        llmServer.setExecutor(llmExecutor);
        llmServer.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                Thread.sleep(450L);
                String sse = """
                        data: {"id":"chat-stress","choices":[{"index":0,"delta":{"role":"assistant","content":"压力测试"}}]}

                        data: {"id":"chat-stress","choices":[{"index":0,"delta":{"content":"响应完成。"},"finish_reason":"stop"}]}

                        data: {"id":"chat-stress","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}

                        data: [DONE]

                        """;
                byte[] body = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        llmServer.start();
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=http://127.0.0.1:" + llmServer.getAddress().getPort(),
                "--agenthub.model=mock-stress",
                "--agenthub.model-api-key=test-key",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--agenthub.auth.enabled=true",
                "--agenthub.auth.admin-user=admin",
                "--agenthub.auth.admin-password=AdminPass123!",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var admin = login(api, "admin", "AdminPass123!");

            var agentResp = send(admin, api, "POST", "agents", Map.of(
                    "name", "压测纯对话助手",
                    "instructions", "简短回答即可。",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of(),
                    "visibility", "SHARED"), Map.of());
            assertEquals(201, agentResp.statusCode(), agentResp::body);
            String agentId = json.readTree(agentResp.body()).path("id").asText();

            var keyResp = send(admin, api, "POST", "api-keys", Map.of(
                    "name", "压测密钥",
                    "allowedAgentIds", List.of(agentId)), Map.of());
            assertEquals(201, keyResp.statusCode(), keyResp::body);
            String secret = json.readTree(keyResp.body()).path("secretKey").asText();

            int total = 16;
            var pool = Executors.newFixedThreadPool(total);
            var ready = new CountDownLatch(total);
            var go = new CountDownLatch(1);
            var okCount = new AtomicInteger();
            var throttledCount = new AtomicInteger();
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            var futures = new ArrayList<Future<String>>();

            try {
                for (int i = 0; i < total; i++) {
                    final int idx = i;
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        HttpResponse<String> resp;
                        if (idx % 3 == 0) {
                            resp = send(client, api, "POST", "v1/agents/" + agentId + "/invoke",
                                    Map.of("input", "req-" + idx, "stream", false),
                                    Map.of("X-API-Key", secret));
                        } else if (idx % 3 == 1) {
                            resp = send(client, api, "POST", "v1/chat/completions",
                                    Map.of("model", agentId, "stream", false,
                                            "messages", List.of(Map.of("role", "user", "content", "req-" + idx))),
                                    Map.of("Authorization", "Bearer " + secret));
                        } else {
                            resp = send(client, api, "POST", "v1/chat/completions",
                                    Map.of("model", agentId, "stream", true,
                                            "messages", List.of(Map.of("role", "user", "content", "req-" + idx))),
                                    Map.of("Authorization", "Bearer " + secret));
                        }
                        int code = resp.statusCode();
                        if (code == 200) {
                            okCount.incrementAndGet();
                            String body = resp.body();
                            if (idx % 3 == 2) {
                                if (!body.contains("[DONE]")) {
                                    return "SSE missing [DONE] on idx=" + idx + ": " + body;
                                }
                                for (String line : body.split("\\r?\\n")) {
                                    String trimmed = line.strip();
                                    if (!trimmed.startsWith("data:")) continue;
                                    String payload = trimmed.substring(5).strip();
                                    if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                                    JsonNode chunk = json.readTree(payload);
                                    String id = chunk.path("id").asText("");
                                    if (!id.startsWith("chatcmpl-") || id.length() <= "chatcmpl-".length()) {
                                        return "SSE chunk missing run id on idx=" + idx + ": " + payload;
                                    }
                                }
                            } else if (!body.contains("压力测试响应完成。")) {
                                return "Unexpected body on idx=" + idx + ": " + body;
                            }
                            return null;
                        }
                        if (code == 429) {
                            throttledCount.incrementAndGet();
                            return null;
                        }
                        return "Unexpected HTTP " + code + " on idx=" + idx + ": " + resp.body();
                    }));
                }

                assertTrue(ready.await(10, TimeUnit.SECONDS));
                go.countDown();
                for (Future<String> future : futures) {
                    String error = future.get(60, TimeUnit.SECONDS);
                    assertNull(error, () -> error);
                }
            } finally {
                pool.shutdownNow();
            }

            assertTrue(okCount.get() >= 2, () -> "Expected successful runs, ok=" + okCount.get());
            assertTrue(throttledCount.get() >= 1,
                    () -> "Expected at least one 429 backpressure response, ok=" + okCount.get()
                            + ", throttled=" + throttledCount.get());
            assertEquals(total, okCount.get() + throttledCount.get());

            // 峰值过后队列恢复健康，无死锁或线程饥饿
            var recovery = send(client, api, "POST", "v1/chat/completions",
                    Map.of("model", agentId, "stream", false,
                            "messages", List.of(Map.of("role", "user", "content", "after-burst"))),
                    Map.of("Authorization", "Bearer " + secret));
            assertEquals(200, recovery.statusCode(), recovery::body);
            assertTrue(recovery.body().contains("压力测试响应完成。"), recovery::body);

            // 临时运行目录应全部清理（允许保留 .secret.key）
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            List<Path> leftovers = List.of();
            while (System.nanoTime() < deadline) {
                try (var stream = Files.list(workspace)) {
                    leftovers = stream.filter(p -> !".secret.key".equals(p.getFileName().toString())).toList();
                }
                if (leftovers.isEmpty()) break;
                Thread.sleep(100);
            }
            final List<Path> remaining = leftovers;
            assertTrue(remaining.isEmpty(), () -> "Leftover run workspaces: " + remaining);
        } finally {
            llmServer.stop(0);
            llmExecutor.shutdownNow();
        }
    }

    @Test
    void blocksSqlInjectionZipTraversalBadOriginAndMalformedInputs(@TempDir Path workspace) throws Exception {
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
            var admin = login(api, "admin", "AdminPass123!");

            // 1. Origin CSRF 防护
            assertEquals(403, send(admin, api, "GET", "studio", null,
                    Map.of("Origin", "https://evil.example")).statusCode());

            // 2. JDBC 自定义 SQL 注入与写操作拦截
            for (String badSql : List.of(
                    "DROP TABLE production",
                    "DELETE FROM production",
                    "SELECT 1; SELECT 2",
                    "INSERT INTO production VALUES ('X', 1)")) {
                var resp = send(admin, api, "POST", "capabilities", Map.of(
                        "id", "bad_sql_" + UUID.randomUUID().toString().substring(0, 6),
                        "description", "SQL 拦截测试",
                        "kind", "JDBC",
                        "source", "external",
                        "operation", "datasource",
                        "jdbc", Map.of("sql", badSql)), Map.of());
                assertEquals(400, resp.statusCode(), () -> "Expected 400 for SQL: " + badSql + ", got: " + resp.body());
            }

            // 2b. 恶意 JDBC URL 与云元数据 HTTP 地址拦截
            for (String badUrl : List.of(
                    "jdbc:h2:mem:x;INIT=RUNSCRIPT FROM 'http://evil/p.sql'",
                    "jdbc:h2:file:/tmp/escape",
                    "jdbc:postgresql://127.0.0.1:5432/db?socketFactory=org.example.Evil")) {
                var resp = send(admin, api, "POST", "capabilities", Map.of(
                        "id", "bad_url_" + UUID.randomUUID().toString().substring(0, 6),
                        "description", "JDBC URL 拦截测试",
                        "kind", "JDBC",
                        "source", "external",
                        "operation", "datasource",
                        "jdbc", Map.of("url", badUrl, "username", "reader")), Map.of());
                assertEquals(400, resp.statusCode(), () -> "Expected 400 for JDBC URL: " + badUrl + ", got: " + resp.body());
            }
            var metaResp = send(admin, api, "POST", "capabilities/check", Map.of(
                    "kind", "HTTP",
                    "source", "external",
                    "operation", "/latest/meta-data",
                    "http", Map.of("method", "GET", "baseUrl", "http://169.254.169.254", "auth", "none")), Map.of());
            assertEquals(400, metaResp.statusCode(), metaResp::body);

            // 3. 技能 queries/ 写操作 SQL 拦截
            String skillMd = "---\nname: sql-guard-test\ndescription: 拦截测试\n---\n步骤";
            assertEquals(201, send(admin, api, "POST", "skills", Map.of("markdown", skillMd), Map.of()).statusCode());
            var badSkillUpdate = send(admin, api, "PUT", "skills/sql-guard-test", Map.of(
                    "markdown", skillMd,
                    "files", Map.of(
                            "queries/queries.yaml", "queries:\n  bad:\n    description: 写操作测试\n",
                            "queries/bad.sql", "UPDATE production SET production_tons = 0")), Map.of());
            assertEquals(400, badSkillUpdate.statusCode(), badSkillUpdate::body);

            // 4. ZIP Slip 路径穿越拦截
            byte[] evilZip = buildZip(Map.of(
                    "SKILL.md", "---\nname: zip-slip\ndescription: test\n---\nbody",
                    "../../evil.txt", "boom"));
            assertEquals(400, uploadZip(admin, api, evilZip).statusCode());

            // 5. 边界与冲突校验
            assertEquals(400, send(admin, api, "POST", "runs",
                    Map.of("agentId", "production-demo", "task", "x".repeat(4001)), Map.of()).statusCode());
            assertEquals(400, send(admin, api, "POST", "skills",
                    Map.of("markdown", "---\nname: bad-vis\ndescription: x\n---\ny", "visibility", "PUBLIC"),
                    Map.of()).statusCode());
            assertEquals(400, send(admin, api, "POST", "agents",
                    Map.of("name", "bad-vis-agent", "instructions", "hi",
                            "releaseId", "production-report-v1", "capabilityIds", List.of(), "visibility", "PUBLIC"),
                    Map.of()).statusCode());
            assertEquals(400, send(admin, api, "POST", "api-keys",
                    Map.of("name", "bad-exp", "expiresInDays", 0), Map.of()).statusCode());
            assertEquals(400, send(admin, api, "POST", "api-keys",
                    Map.of("name", "bad-exp-2", "expiresInDays", 9999), Map.of()).statusCode());

            // 重复用户名 -> 409
            assertEquals(201, send(admin, api, "POST", "users",
                    Map.of("username", "dupuser", "displayName", "Dup", "password", "StrongPass1!", "role", "VIEWER"),
                    Map.of()).statusCode());
            assertEquals(409, send(admin, api, "POST", "users",
                    Map.of("username", "dupuser", "displayName", "Dup2", "password", "StrongPass1!", "role", "VIEWER"),
                    Map.of()).statusCode());

            // OpenAI 接口非法消息体 -> 400
            var keyResp = send(admin, api, "POST", "api-keys", Map.of("name", "边界校验密钥"), Map.of());
            assertEquals(201, keyResp.statusCode());
            String key = json.readTree(keyResp.body()).path("secretKey").asText();
            assertEquals(400, send(HttpClient.newHttpClient(), api, "POST", "v1/chat/completions",
                    Map.of("model", "production-demo", "messages", List.of()),
                    Map.of("X-API-Key", key)).statusCode());
            assertEquals(400, send(HttpClient.newHttpClient(), api, "POST", "v1/chat/completions",
                    Map.of("model", "production-demo",
                            "messages", List.of(Map.of("role", "assistant", "content", "only assistant"))),
                    Map.of("X-API-Key", key)).statusCode());

            // 循环委派防环 -> 400
            var aResp = send(admin, api, "POST", "agents", Map.of(
                    "name", "环路A", "instructions", "A", "releaseId", "production-report-v1",
                    "capabilityIds", List.of()), Map.of());
            var bResp = send(admin, api, "POST", "agents", Map.of(
                    "name", "环路B", "instructions", "B", "releaseId", "production-report-v1",
                    "capabilityIds", List.of()), Map.of());
            String aId = json.readTree(aResp.body()).path("id").asText();
            String bId = json.readTree(bResp.body()).path("id").asText();
            assertEquals(200, send(admin, api, "PUT", "agents/" + aId, Map.of(
                    "name", "环路A", "instructions", "A", "releaseId", "production-report-v1",
                    "capabilityIds", List.of(), "subAgentIds", List.of(bId)), Map.of()).statusCode());
            assertEquals(400, send(admin, api, "PUT", "agents/" + bId, Map.of(
                    "name", "环路B", "instructions", "B", "releaseId", "production-report-v1",
                    "capabilityIds", List.of(), "subAgentIds", List.of(aId)), Map.of()).statusCode());
        }
    }

    @Test
    void preservesStateAndRecoversInterruptedRunsAcrossRestart(@TempDir Path tempDir) throws Exception {
        String jdbcUrl = "jdbc:h2:mem:persist-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        Path workspace = tempDir.resolve("ws");
        String adminCookieHeader;
        String viewerId;
        String agentId;
        String convId;
        String apiKeySecret;
        String syntheticRunId = "interrupted-" + UUID.randomUUID();

        // Boot 1
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--agenthub.auth.enabled=true",
                "--agenthub.auth.admin-user=admin",
                "--agenthub.auth.admin-password=AdminPass123!",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=" + jdbcUrl)) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var adminRaw = HttpClient.newHttpClient();
            var loginResp = send(adminRaw, api, "POST", "auth/login",
                    Map.of("username", "admin", "password", "AdminPass123!"), Map.of());
            assertEquals(200, loginResp.statusCode());
            String setCookie = loginResp.headers().firstValue("Set-Cookie").orElseThrow();
            adminCookieHeader = setCookie.split(";", 2)[0];

            var viewerCreate = send(adminRaw, api, "POST", "users",
                    Map.of("username", "viewer1", "displayName", "持久化用户", "password", "ViewPass1!", "role", "VIEWER"),
                    Map.of("Cookie", adminCookieHeader));
            assertEquals(201, viewerCreate.statusCode(), viewerCreate::body);
            viewerId = json.readTree(viewerCreate.body()).path("id").asText();

            var agentCreate = send(adminRaw, api, "POST", "agents", Map.of(
                    "name", "跨重启授权助手",
                    "instructions", "回答 ST-001 产量",
                    "releaseId", "production-report-v1",
                    "capabilityIds", List.of("production_by_station", "preview_report"),
                    "visibility", "RESTRICTED",
                    "allowedUserIds", List.of(viewerId),
                    "allowedRoles", List.of()), Map.of("Cookie", adminCookieHeader));
            assertEquals(201, agentCreate.statusCode(), agentCreate::body);
            agentId = json.readTree(agentCreate.body()).path("id").asText();

            var viewer = login(api, "viewer1", "ViewPass1!");
            var convResp = send(viewer, api, "POST", "conversations",
                    Map.of("agentId", agentId, "title", "重启保留对话"), Map.of());
            assertEquals(201, convResp.statusCode(), convResp::body);
            convId = json.readTree(convResp.body()).path("id").asText();

            var msgResp = send(viewer, api, "POST", "conversations/" + convId + "/messages",
                    Map.of("message", "查询 ST-001"), Map.of());
            assertEquals(202, msgResp.statusCode(), msgResp::body);
            String runId = json.readTree(msgResp.body()).path("id").asText();
            assertEquals("SUCCEEDED", awaitRun(viewer, api, runId).path("status").asText());

            var keyResp = send(viewer, api, "POST", "api-keys",
                    Map.of("name", "跨重启密钥", "allowedAgentIds", List.of(agentId)), Map.of());
            assertEquals(201, keyResp.statusCode(), keyResp::body);
            apiKeySecret = json.readTree(keyResp.body()).path("secretKey").asText();

            // 模拟异常停机时仍处于 RUNNING 的任务
            var jdbc = context.getBean(JdbcTemplate.class);
            jdbc.update("""
                    INSERT INTO runs (id, status, agent_id, agent_name, is_draft, task, created_at, created_epoch_ms, owner_id, depth)
                    VALUES (?, 'RUNNING', ?, '跨重启授权助手', FALSE, '异常中断任务', ?, ?, ?, 0)
                    """, syntheticRunId, agentId, Instant.now().toString(), System.currentTimeMillis(), viewerId);
        }

        // Boot 2：同文件库重启
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--agenthub.auth.enabled=true",
                "--agenthub.auth.admin-user=admin",
                "--agenthub.auth.admin-password=AdminPass123!",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=" + jdbcUrl)) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var raw = HttpClient.newHttpClient();

            // 原管理员 Cookie 会话仍然有效
            assertEquals(200, send(raw, api, "GET", "studio", null,
                    Map.of("Cookie", adminCookieHeader)).statusCode());

            // 模拟中断的 RUNNING 任务启动后自动标记为 INTERRUPTED
            var recovered = send(raw, api, "GET", "runs/" + syntheticRunId, null,
                    Map.of("Cookie", adminCookieHeader));
            assertEquals(200, recovered.statusCode(), recovered::body);
            assertEquals("INTERRUPTED", json.readTree(recovered.body()).path("status").asText(), recovered::body);

            // viewer1 历史对话与消息仍保留
            var viewer = login(api, "viewer1", "ViewPass1!");
            var conv = send(viewer, api, "GET", "conversations/" + convId, null, Map.of());
            assertEquals(200, conv.statusCode(), conv::body);
            assertTrue(conv.body().contains("128.50"), conv::body);

            // 原 API Key 重启后仍可用并能调用受限智能体
            var invoke = send(raw, api, "POST", "v1/agents/" + agentId + "/invoke",
                    Map.of("input", "重启后查询 ST-001", "stream", false),
                    Map.of("Authorization", "Bearer " + apiKeySecret));
            assertEquals(200, invoke.statusCode(), invoke::body);
            assertEquals("SUCCEEDED", json.readTree(invoke.body()).path("status").asText(), invoke::body);
        }
    }

    private byte[] buildZip(Map<String, String> entries) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private HttpResponse<String> uploadZip(HttpClient client, URI api, byte[] zipBytes) throws Exception {
        String boundary = "----AgentHubBoundary" + UUID.randomUUID();
        var body = new ByteArrayOutputStream();
        String header = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"evil.zip\"\r\n"
                + "Content-Type: application/zip\r\n\r\n";
        body.write(header.getBytes(StandardCharsets.UTF_8));
        body.write(zipBytes);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var req = HttpRequest.newBuilder(api.resolve("skills/import")).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode awaitRun(HttpClient client, URI api, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            var resp = send(client, api, "GET", "runs/" + runId, null, Map.of());
            assertEquals(200, resp.statusCode(), resp::body);
            JsonNode run = json.readTree(resp.body());
            if (!List.of("QUEUED", "RUNNING").contains(run.path("status").asText())) {
                return run;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("运行未在时限内完成: " + runId);
    }

    private HttpClient login(URI api, String username, String password) throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        var resp = send(client, api, "POST", "auth/login",
                Map.of("username", username, "password", password), Map.of());
        assertEquals(200, resp.statusCode(), resp::body);
        return client;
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
