package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.server.AgentHubApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

class ModelProfilesTest {
    private static final String SECRET = "super-secret-value";
    private static final String DIRECT_KEY = "12345678-0000-4000-8000-00000000cafe";
    private static final String ROTATED_KEY = "sk-rotated-9988776655abcd";
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void persistsProfilesAndRestoresActiveSelectionAcrossRestarts(@TempDir Path tempDir) throws Exception {
        Path workspace = tempDir.resolve("workspace");
        // 使用 DB_CLOSE_DELAY=-1 的命名内存库模拟跨进程重启时的持久存储，避免受限于 Windows 沙箱下 Files.isWritable 误报
        String dbUrl = "jdbc:h2:mem:model-profiles-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String profileId;

        // 首次启动：新增并激活 OpenAI 兼容模型，确认不回显真实密钥
        try (var context = start(workspace, dbUrl)) {
            URI api = apiUri(context);

            var initial = call(api, "GET", "model-settings", null, 200);
            assertEquals("DEMO", initial.path("mode").asText());
            assertEquals("__deployed__", initial.path("activeProfileId").asText());
            assertEquals(0, initial.path("profiles").size());

            // 内置选项不可删除
            call(api, "DELETE", "model-settings/profiles/__deployed__", null, 400);
            call(api, "DELETE", "model-settings/profiles/__demo__", null, 400);

            var createdResp = send(api, "POST", "model-settings/profiles", Map.of(
                    "name", "内网 Qwen-27B",
                    "mode", "OPENAI",
                    "modelName", "qwen-27b",
                    "baseUrl", "http://127.0.0.1:9",
                    "completionsPath", "/v1/chat/completions",
                    "credentialRef", "MY_OPENAI_KEY",
                    "activate", true
            ));
            assertEquals(201, createdResp.statusCode(), createdResp::body);
            assertFalse(createdResp.body().contains(SECRET), "响应不得包含真实密钥");
            JsonNode created = json.readTree(createdResp.body());
            profileId = created.path("id").asText();
            assertFalse(profileId.isBlank());
            assertEquals("MY_OPENAI_KEY", created.path("credentialRef").asText());

            var statusResp = send(api, "GET", "model-settings", null);
            assertEquals(200, statusResp.statusCode(), statusResp::body);
            assertFalse(statusResp.body().contains(SECRET), "状态接口不得包含真实密钥");
            JsonNode status = json.readTree(statusResp.body());
            assertEquals("OPENAI", status.path("mode").asText());
            assertEquals("qwen-27b", status.path("modelName").asText());
            assertEquals(profileId, status.path("activeProfileId").asText());
            assertEquals("内网 Qwen-27B", status.path("activeLabel").asText());
            assertTrue(status.path("overridden").asBoolean());
            assertEquals(1, status.path("profiles").size());

            var studio = call(api, "GET", "studio", null, 200);
            assertEquals("OPENAI", studio.path("mode").asText());
            assertEquals("qwen-27b", studio.path("model").asText());
            assertEquals("内网 Qwen-27B", studio.path("modelLabel").asText());
        }

        // 重启：启动全新 Spring 上下文连接同一数据库，验证自动恢复上次选中的模型
        try (var context = start(workspace, dbUrl)) {
            URI api = apiUri(context);

            var restored = call(api, "GET", "model-settings", null, 200);
            assertEquals("OPENAI", restored.path("mode").asText());
            assertEquals("qwen-27b", restored.path("modelName").asText());
            assertEquals(profileId, restored.path("activeProfileId").asText());
            assertEquals("内网 Qwen-27B", restored.path("activeLabel").asText());
            assertEquals(1, restored.path("profiles").size());

            var studio = call(api, "GET", "studio", null, 200);
            assertEquals("OPENAI", studio.path("mode").asText());
            assertEquals("qwen-27b", studio.path("model").asText());
            assertEquals("内网 Qwen-27B", studio.path("modelLabel").asText());

            // 切换到离线演示再切回
            var demo = call(api, "POST", "model-settings/profiles/__demo__/activate", null, 200);
            assertEquals("DEMO", demo.path("mode").asText());
            assertEquals("__demo__", demo.path("activeProfileId").asText());
            assertEquals("离线演示模型", demo.path("activeLabel").asText());

            var reactivated = call(api, "POST", "model-settings/profiles/" + profileId + "/activate", null, 200);
            assertEquals("OPENAI", reactivated.path("mode").asText());
            assertEquals("qwen-27b", reactivated.path("modelName").asText());
            assertEquals(profileId, reactivated.path("activeProfileId").asText());

            // 更新当前生效模型：立即生效于运行状态和总览
            var updated = call(api, "PUT", "model-settings/profiles/" + profileId, Map.of(
                    "name", "内网 Qwen-32B",
                    "mode", "OPENAI",
                    "modelName", "qwen-32b",
                    "baseUrl", "http://127.0.0.1:9",
                    "completionsPath", "/v1/chat/completions",
                    "credentialRef", "MY_OPENAI_KEY"
            ), 200);
            assertEquals("qwen-32b", updated.path("modelName").asText());
            var afterUpdate = call(api, "GET", "model-settings", null, 200);
            assertEquals("qwen-32b", afterUpdate.path("modelName").asText());
            assertEquals("内网 Qwen-32B", afterUpdate.path("activeLabel").asText());
            var studioAfterUpdate = call(api, "GET", "studio", null, 200);
            assertEquals("qwen-32b", studioAfterUpdate.path("model").asText());
            assertEquals("内网 Qwen-32B", studioAfterUpdate.path("modelLabel").asText());

            // 仅保存第二个配置（不切换）
            var second = call(api, "POST", "model-settings/profiles", Map.of(
                    "name", "备用 DashScope",
                    "mode", "DASHSCOPE",
                    "modelName", "qwen-max",
                    "credentialRef", "MY_OPENAI_KEY",
                    "activate", false
            ), 201);
            assertNotEquals(profileId, second.path("id").asText());
            var afterSecond = call(api, "GET", "model-settings", null, 200);
            assertEquals(profileId, afterSecond.path("activeProfileId").asText());
            assertEquals(2, afterSecond.path("profiles").size());

            // 删除当前生效模型：自动回退到部署默认（DEMO）
            assertEquals(204, send(api, "DELETE", "model-settings/profiles/" + profileId, null).statusCode());
            var afterDelete = call(api, "GET", "model-settings", null, 200);
            assertEquals("DEMO", afterDelete.path("mode").asText());
            assertEquals("__deployed__", afterDelete.path("activeProfileId").asText());
            assertFalse(afterDelete.path("overridden").asBoolean());
            assertEquals(1, afterDelete.path("profiles").size());
        }
    }

    @Test
    void storesDirectApiKeyEncryptedAndNeverExposesPlaintext(@TempDir Path tempDir) throws Exception {
        Path workspace = tempDir.resolve("workspace");
        String dbUrl = "jdbc:h2:mem:model-secrets-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String profileId;

        // 首次启动：直接输入以数字开头的 UUID API Key 新建并激活模型
        try (var context = start(workspace, dbUrl)) {
            URI api = apiUri(context);
            var createdResp = send(api, "POST", "model-settings/profiles", Map.of(
                    "name", "直连 Qwen-27B",
                    "mode", "OPENAI",
                    "modelName", "qwen-27b",
                    "baseUrl", "http://127.0.0.1:9",
                    "completionsPath", "/v1/chat/completions",
                    "apiKey", DIRECT_KEY,
                    "activate", true
            ));
            assertEquals(201, createdResp.statusCode(), createdResp::body);
            assertFalse(createdResp.body().contains(DIRECT_KEY), "创建响应不得包含明文 API Key");
            JsonNode created = json.readTree(createdResp.body());
            profileId = created.path("id").asText();
            assertTrue(created.path("hasSecret").asBoolean());
            assertEquals("****cafe", created.path("secretHint").asText());
            assertEquals("", created.path("credentialRef").asText());

            var statusResp = send(api, "GET", "model-settings", null);
            assertEquals(200, statusResp.statusCode(), statusResp::body);
            assertFalse(statusResp.body().contains(DIRECT_KEY), "状态响应不得包含明文 API Key");

            var studioResp = send(api, "GET", "studio", null);
            assertEquals(200, studioResp.statusCode(), studioResp::body);
            assertFalse(studioResp.body().contains(DIRECT_KEY), "总览响应不得包含明文 API Key");

            // 检查数据库中 catalog 与 secrets 表均不含明文
            var jdbc = context.getBean(JdbcTemplate.class);
            var payloads = jdbc.queryForList("SELECT payload FROM catalog WHERE kind = 'model_profile'", String.class);
            assertFalse(payloads.isEmpty());
            payloads.forEach(p -> assertFalse(p.contains(DIRECT_KEY), "catalog 不得保存明文 API Key"));
            var ciphertexts = jdbc.queryForList("SELECT ciphertext FROM secrets WHERE id = ?",
                    String.class, "model-profile:" + profileId);
            assertEquals(1, ciphertexts.size());
            assertTrue(ciphertexts.getFirst().startsWith("v1:"));
            assertFalse(ciphertexts.getFirst().contains(DIRECT_KEY), "secrets 表不得保存明文 API Key");
        }

        // 重启：同一 workspace（复用 .secret.key）与共享 H2 库，验证自动解密恢复
        try (var context = start(workspace, dbUrl)) {
            URI api = apiUri(context);
            var jdbc = context.getBean(JdbcTemplate.class);

            var restored = call(api, "GET", "model-settings", null, 200);
            assertEquals("OPENAI", restored.path("mode").asText());
            assertEquals(profileId, restored.path("activeProfileId").asText());
            assertEquals("直连 Qwen-27B", restored.path("activeLabel").asText());

            // 编辑时留空 apiKey：保留原加密凭据与脱敏尾号
            var kept = call(api, "PUT", "model-settings/profiles/" + profileId, Map.of(
                    "name", "直连 Qwen-27B（已改名）",
                    "mode", "OPENAI",
                    "modelName", "qwen-27b",
                    "baseUrl", "http://127.0.0.1:9",
                    "completionsPath", "/v1/chat/completions",
                    "apiKey", "",
                    "clearSecret", false
            ), 200);
            assertTrue(kept.path("hasSecret").asBoolean());
            assertEquals("****cafe", kept.path("secretHint").asText());

            // 轮换新的 apiKey：更新密文和尾号且不泄露新明文
            var rotatedResp = send(api, "PUT", "model-settings/profiles/" + profileId, Map.of(
                    "name", "直连 Qwen-27B（已轮换）",
                    "mode", "OPENAI",
                    "modelName", "qwen-27b",
                    "baseUrl", "http://127.0.0.1:9",
                    "completionsPath", "/v1/chat/completions",
                    "apiKey", ROTATED_KEY,
                    "clearSecret", false
            ));
            assertEquals(200, rotatedResp.statusCode(), rotatedResp::body);
            assertFalse(rotatedResp.body().contains(ROTATED_KEY), "轮换响应不得包含明文 API Key");
            assertEquals("****abcd", json.readTree(rotatedResp.body()).path("secretHint").asText());

            // 切换到环境变量引用模式（clearSecret=true）：清理 secrets 表
            var switchedToEnv = call(api, "PUT", "model-settings/profiles/" + profileId, Map.of(
                    "name", "环境变量 Qwen-27B",
                    "mode", "OPENAI",
                    "modelName", "qwen-27b",
                    "baseUrl", "http://127.0.0.1:9",
                    "completionsPath", "/v1/chat/completions",
                    "credentialRef", "MY_OPENAI_KEY",
                    "apiKey", "",
                    "clearSecret", true
            ), 200);
            assertFalse(switchedToEnv.path("hasSecret").asBoolean());
            assertEquals("MY_OPENAI_KEY", switchedToEnv.path("credentialRef").asText());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM secrets WHERE id = ?",
                    Integer.class, "model-profile:" + profileId));

            // 再新建一个直连密钥模型，删除时同步清除 secrets 表记录
            var second = call(api, "POST", "model-settings/profiles", Map.of(
                    "name", "待删除模型",
                    "mode", "OPENAI",
                    "modelName", "qwen-27b",
                    "baseUrl", "http://127.0.0.1:9",
                    "completionsPath", "/v1/chat/completions",
                    "apiKey", DIRECT_KEY,
                    "activate", false
            ), 201);
            String secondId = second.path("id").asText();
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM secrets WHERE id = ?",
                    Integer.class, "model-profile:" + secondId));
            assertEquals(204, send(api, "DELETE", "model-settings/profiles/" + secondId, null).statusCode());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM secrets WHERE id = ?",
                    Integer.class, "model-profile:" + secondId));
        }
    }

    private ServletWebServerApplicationContext start(Path workspace, String dbUrl) {
        return (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=",
                "--agenthub.model-api-key=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=",
                "--agenthub.query.url=",
                "--agenthub.mcp-endpoint=",
                "--MY_OPENAI_KEY=" + SECRET,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--spring.datasource.url=" + dbUrl);
    }

    private static URI apiUri(ServletWebServerApplicationContext context) {
        return URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
    }

    private JsonNode call(URI api, String method, String path, Object body, int expectedStatus) throws Exception {
        var response = send(api, method, path, body);
        assertEquals(expectedStatus, response.statusCode(), () -> method + " " + path + " -> " + response.body());
        return response.body().isBlank() ? json.nullNode() : json.readTree(response.body());
    }

    private HttpResponse<String> send(URI api, String method, String path, Object body) throws Exception {
        var builder = HttpRequest.newBuilder(api.resolve(path));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
