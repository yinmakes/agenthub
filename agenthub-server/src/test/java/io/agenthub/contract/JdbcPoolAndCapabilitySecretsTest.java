package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.server.AgentHubApplication;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.ToolAssembler;
import io.agenthub.server.plugin.connections.JdbcConnections;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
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

/** 验证 Flyway 迁移（新库与历史库基线化）、外部 JDBC HikariCP 池化复用与回收，以及三类能力接入 SecretVault。 */
class JdbcPoolAndCapabilitySecretsTest {
    private static final String HTTP_SECRET = "cap-http-secret-token-7788";
    private static final String JDBC_SECRET = "cap-jdbc-pass-9900";
    private static final String MCP_SECRET = "cap-mcp-bearer-3344";

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void flywayMigratesFreshAndBaselineDatabases(@TempDir Path workspace) throws Exception {
        String freshUrl = "jdbc:h2:mem:flyway-fresh-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var context = start(workspace, freshUrl)) {
            var jdbc = context.getBean(JdbcTemplate.class);
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"success\" = TRUE AND \"version\" IS NOT NULL AND \"version\" <> '0'",
                    Integer.class);
            assertEquals(8, count, "新库应由 Flyway 执行 V001~V008");
        }

        // 模拟历史库：已有 catalog 表，但无 flyway_schema_history 表
        String legacyUrl = "jdbc:h2:mem:flyway-legacy-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var conn = DriverManager.getConnection(legacyUrl, "sa", "");
             var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE catalog (
                        kind VARCHAR(24) NOT NULL,
                        id VARCHAR(120) NOT NULL,
                        payload TEXT NOT NULL,
                        modified_at BIGINT NOT NULL,
                        PRIMARY KEY (kind, id)
                    )
                    """);
            stmt.execute("INSERT INTO catalog VALUES ('capability', 'keep_me', '{\"id\":\"keep_me\"}', 1)");
        }
        try (var context = start(workspace, legacyUrl)) {
            var jdbc = context.getBean(JdbcTemplate.class);
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"success\" = TRUE AND \"version\" IS NOT NULL AND \"version\" <> '0'",
                    Integer.class);
            assertEquals(8, count, "历史库应基线化为 0 并幂等完成 V001~V008");
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM catalog WHERE id = 'keep_me'", Integer.class));
        }
    }

    @Test
    void poolsExternalJdbcAndEncryptsCapabilitySecrets(@TempDir Path workspace) throws Exception {
        String extJdbcUrl = "jdbc:h2:mem:pooled-ext-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String extJdbcUrl2 = "jdbc:h2:mem:pooled-ext2-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var c1 = DriverManager.getConnection(extJdbcUrl, "reader", JDBC_SECRET);
             var s1 = c1.createStatement()) {
            s1.execute("CREATE TABLE metrics (k VARCHAR(32), v INT)");
            s1.execute("INSERT INTO metrics VALUES ('ok', 42)");
        }
        try (var c2 = DriverManager.getConnection(extJdbcUrl2, "reader", JDBC_SECRET);
             var s2 = c2.createStatement()) {
            s2.execute("CREATE TABLE metrics (k VARCHAR(32), v INT)");
            s2.execute("INSERT INTO metrics VALUES ('ok', 99)");
        }

        var seenHttpAuth = new AtomicReference<String>();
        var seenMcpAuth = new AtomicReference<String>();
        var mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/api/ping", exchange -> {
            try (exchange) {
                seenHttpAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        mockServer.createContext("/mcp", exchange -> replyMcp(exchange, seenMcpAuth));
        mockServer.createContext("/", exchange -> {
            try (exchange) { exchange.sendResponseHeaders(200, -1); }
        });
        mockServer.start();

        String dbUrl = "jdbc:h2:mem:cap-secrets-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var context = start(workspace, dbUrl)) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var jdbc = context.getBean(JdbcTemplate.class);
            var pools = context.getBean(JdbcConnections.class);
            var capabilities = context.getBean(CapabilityService.class);
            var assembler = context.getBean(ToolAssembler.class);
            var pack = new SkillPack("---\nname: t\ndescription: 测试\n---\n测试", Map.of());
            String origin = "http://127.0.0.1:" + mockServer.getAddress().getPort();

            // 1. JDBC 探活不创建常驻连接池
            var jdbcCheck = call(api, "POST", "capabilities/check", Map.of(
                    "kind", "JDBC", "source", "external", "operation", "datasource",
                    "jdbc", Map.of("url", extJdbcUrl, "username", "reader"),
                    "secret", JDBC_SECRET), 200);
            assertTrue(jdbcCheck.path("message").asText().startsWith("连接成功"));
            assertEquals(0, pools.activePoolCount(), "测试连接不应建立常驻连接池");

            // 2. JDBC 直存加密密码登记，验证不泄露明文、查询复用池、更新回收旧池、删除清理密文与池
            var jdbcRegResp = send(api, "POST", "capabilities", Map.of(
                    "id", "pooled_db", "description", "池化外部库", "kind", "JDBC",
                    "source", "external", "operation", "datasource",
                    "jdbc", Map.of("url", extJdbcUrl, "username", "reader",
                            "sql", "SELECT k, v FROM metrics WHERE k = 'ok'"),
                    "secret", JDBC_SECRET));
            assertEquals(201, jdbcRegResp.statusCode(), jdbcRegResp::body);
            assertFalse(jdbcRegResp.body().contains(JDBC_SECRET));
            JsonNode jdbcReg = json.readTree(jdbcRegResp.body());
            assertTrue(jdbcReg.at("/jdbc/hasSecret").asBoolean());
            assertEquals("****9900", jdbcReg.at("/jdbc/secretHint").asText());
            assertNoPlaintextInDb(jdbc, "pooled_db", JDBC_SECRET);

            // 连续装配与调用两次，池数量保持为 1
            Capability pooledCap = capabilities.require("pooled_db");
            var firstSource = pools.source(pooledCap);
            var secondSource = pools.source(pooledCap);
            assertSame(firstSource, secondSource, "相同外部库配置应复用同一个 HikariCP 池");
            assertEquals(1, pools.activePoolCount());
            assertEquals(42, ((Number) firstSource.query("SELECT v FROM metrics WHERE k = 'ok'", Map.of())
                    .getFirst().get("V")).intValue());

            // 行内测试（仅传 saved capability，不传 secret）自动从 SecretVault 解密
            var savedCheck = call(api, "POST", "capabilities/check",
                    json.convertValue(pooledCap, Map.class), 200);
            assertTrue(savedCheck.path("message").asText().startsWith("连接成功"));

            // 修改 JDBC URL 后，旧池被回收；重新使用新 URL 仅保留 1 个池
            var updatedJdbc = call(api, "PUT", "capabilities/pooled_db", Map.of(
                    "id", "pooled_db", "description", "池化外部库（已切换）", "kind", "JDBC",
                    "source", "external", "operation", "datasource",
                    "jdbc", Map.of("url", extJdbcUrl2, "username", "reader",
                            "sql", "SELECT k, v FROM metrics WHERE k = 'ok'"),
                    "secret", "", "clearSecret", false), 200);
            assertTrue(updatedJdbc.at("/jdbc/hasSecret").asBoolean());
            assertEquals(0, pools.activePoolCount(), "更新能力配置后应回收旧连接池");
            var newSource = pools.source(capabilities.require("pooled_db"));
            assertEquals(1, pools.activePoolCount());
            assertEquals(99, ((Number) newSource.query("SELECT v FROM metrics WHERE k = 'ok'", Map.of())
                    .getFirst().get("V")).intValue());

            // 删除 JDBC 能力：同步关闭池并清理 secrets
            assertEquals(204, send(api, "DELETE", "capabilities/pooled_db", null).statusCode());
            assertEquals(0, pools.activePoolCount());
            assertEquals(0, secretCount(jdbc, "pooled_db"));

            // 3. HTTP 直存加密 Bearer Token：登记、调用验证请求头、留空编辑保留、删除清理
            var httpRegResp = send(api, "POST", "capabilities", Map.of(
                    "id", "sec_http", "description", "加密 HTTP", "kind", "HTTP",
                    "source", "external", "operation", "/api/ping",
                    "http", Map.of("method", "GET", "baseUrl", origin, "auth", "bearer"),
                    "secret", HTTP_SECRET));
            assertEquals(201, httpRegResp.statusCode(), httpRegResp::body);
            assertFalse(httpRegResp.body().contains(HTTP_SECRET));
            assertEquals("****7788", json.readTree(httpRegResp.body()).at("/http/secretHint").asText());
            assertNoPlaintextInDb(jdbc, "sec_http", HTTP_SECRET);

            var httpToolkit = new Toolkit();
            assembler.assemble(List.of(capabilities.require("sec_http")), pack)
                    .forEach(binding -> binding.register(httpToolkit));
            var httpRes = httpToolkit.getTool("sec_http").callAsync(ToolCallParam.builder()
                    .toolUseBlock(ToolUseBlock.builder().id("h1").name("sec_http").input(Map.of()).build())
                    .input(Map.of()).build()).block(Duration.ofSeconds(5));
            assertNotNull(httpRes);
            assertEquals(ToolResultState.SUCCESS, httpRes.getState(), httpRes::toString);
            assertEquals("Bearer " + HTTP_SECRET, seenHttpAuth.get());

            // 留空 secret 编辑描述：保留加密密钥
            var httpEdited = call(api, "PUT", "capabilities/sec_http", Map.of(
                    "id", "sec_http", "description", "加密 HTTP（改）", "kind", "HTTP",
                    "source", "external", "operation", "/api/ping",
                    "http", Map.of("method", "GET", "baseUrl", origin, "auth", "bearer"),
                    "secret", "", "clearSecret", false), 200);
            assertTrue(httpEdited.at("/http/hasSecret").asBoolean());
            assertEquals("****7788", httpEdited.at("/http/secretHint").asText());

            // 切换为环境变量引用：清除 secrets
            var httpEnv = call(api, "PUT", "capabilities/sec_http", Map.of(
                    "id", "sec_http", "description", "环境变量 HTTP", "kind", "HTTP",
                    "source", "external", "operation", "/api/ping",
                    "http", Map.of("method", "GET", "baseUrl", origin, "auth", "bearer", "credentialRef", "EXT_ENV_TOKEN"),
                    "secret", "", "clearSecret", true), 200);
            assertFalse(httpEnv.at("/http/hasSecret").asBoolean());
            assertEquals(0, secretCount(jdbc, "sec_http"));
            assertEquals(204, send(api, "DELETE", "capabilities/sec_http", null).statusCode());

            // 4. MCP 直存加密令牌：POST 发现工具、登记并调用验证 Bearer 头、删除清理
            String mcpEndpoint = origin + "/mcp";
            var discovered = call(api, "POST", "capabilities/mcp-tools", Map.of(
                    "endpoint", mcpEndpoint, "secret", MCP_SECRET), 200);
            assertEquals("echo_tool", discovered.get(0).asText());
            assertEquals("Bearer " + MCP_SECRET, seenMcpAuth.get());

            var mcpRegResp = send(api, "POST", "capabilities", Map.of(
                    "id", "sec_mcp", "description", "加密 MCP", "kind", "MCP",
                    "source", "external", "operation", "echo_tool",
                    "mcp", Map.of("endpoint", mcpEndpoint),
                    "secret", MCP_SECRET));
            assertEquals(201, mcpRegResp.statusCode(), mcpRegResp::body);
            assertFalse(mcpRegResp.body().contains(MCP_SECRET));
            assertEquals("****3344", json.readTree(mcpRegResp.body()).at("/mcp/secretHint").asText());
            assertNoPlaintextInDb(jdbc, "sec_mcp", MCP_SECRET);

            // 使用已保存能力 ID（不传 secret）再次发现工具
            seenMcpAuth.set(null);
            var rediscovered = call(api, "POST", "capabilities/mcp-tools", Map.of(
                    "id", "sec_mcp", "endpoint", mcpEndpoint, "secret", ""), 200);
            assertEquals("echo_tool", rediscovered.get(0).asText());
            assertEquals("Bearer " + MCP_SECRET, seenMcpAuth.get());

            assertEquals(204, send(api, "DELETE", "capabilities/sec_mcp", null).statusCode());
            assertEquals(0, secretCount(jdbc, "sec_mcp"));
        } finally {
            mockServer.stop(0);
        }
    }

    private void replyMcp(HttpExchange exchange, AtomicReference<String> seenAuth) throws IOException {
        try (exchange) {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode req = json.readTree(exchange.getRequestBody());
            if (!req.has("id")) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            Object result = switch (req.path("method").asText()) {
                case "initialize" -> Map.of(
                        "protocolVersion", req.path("params").path("protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "secret-mcp", "version", "1"));
                case "tools/list" -> Map.of("tools", List.of(Map.of(
                        "name", "echo_tool", "description", "Echo",
                        "inputSchema", Map.of("type", "object", "properties", Map.of()))));
                default -> Map.of();
            };
            byte[] resp = json.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", req.get("id"), "result", result));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
        }
    }

    private static void assertNoPlaintextInDb(JdbcTemplate jdbc, String id, String plaintext) {
        String payload = jdbc.queryForObject(
                "SELECT payload FROM catalog WHERE kind = 'capability' AND id = ?", String.class, id);
        assertNotNull(payload);
        assertFalse(payload.contains(plaintext), "catalog 不得保存明文凭据");
        String ciphertext = jdbc.queryForObject(
                "SELECT ciphertext FROM secrets WHERE id = ?", String.class, "capability:" + id);
        assertNotNull(ciphertext);
        assertTrue(ciphertext.startsWith("v1:"));
        assertFalse(ciphertext.contains(plaintext), "secrets 不得保存明文凭据");
    }

    private static Integer secretCount(JdbcTemplate jdbc, String id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM secrets WHERE id = ?", Integer.class, "capability:" + id);
    }

    private ServletWebServerApplicationContext start(Path workspace, String dbUrl) {
        return (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=", "--agenthub.model-api-key=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--EXT_ENV_TOKEN=env-secret-value",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=" + dbUrl);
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
