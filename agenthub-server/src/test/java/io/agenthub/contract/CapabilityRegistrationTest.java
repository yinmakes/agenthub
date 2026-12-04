package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.server.AgentHubApplication;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.ToolAssembler;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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

import static org.junit.jupiter.api.Assertions.*;

/** 外部接入：HTTP 按能力配置请求模板，数据源按能力配置连接与自定义 SQL，凭据只以引用名出现。 */
class CapabilityRegistrationTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private URI api;

    @Test
    void externalHttpAndJdbcCapabilitiesCarryTheirOwnConnectionDetails(@TempDir Path workspace) throws Exception {
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var seen = new AtomicReference<String>();
        upstream.createContext("/api/orders/", exchange -> {
            try (exchange) {
                seen.set(exchange.getRequestURI().getRawPath() + "?" + exchange.getRequestURI().getRawQuery()
                        + " " + exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] body = "{\"data\":{\"no\":\"A-1\",\"station\":\"ST-001\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        // 服务地址本身对探活请求返回 200；具体路径仍由 /api/orders/ 处理。
        upstream.createContext("/", exchange -> { try (exchange) { exchange.sendResponseHeaders(200, -1); } });
        upstream.start();
        var refusing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        refusing.createContext("/", exchange -> { try (exchange) { exchange.sendResponseHeaders(404, -1); } });
        refusing.start();
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.mcp-endpoint=", "--agenthub.query.url=",
                "--ORDER_API_TOKEN=secret-token", "--spring.datasource.username=sa",
                "--spring.datasource.password=", "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();

            // 测试连接：HEAD 可达即可，凭据引用必须能在部署配置中解析
            var check = call("POST", "capabilities/check", Map.of("kind", "HTTP", "source", "external",
                    "operation", "/api/orders/{{orderId}}?station={{station}}",
                    "http", Map.of("method", "GET", "baseUrl", origin, "auth", "bearer", "credentialRef", "ORDER_API_TOKEN")), 200);
            assertTrue(check.path("message").asText().contains("服务可达"), check::toString);
            assertTrue(check.path("message").asText().contains("orderId、station"), check::toString);
            assertFalse(check.path("warning").asBoolean(), check::toString);
            // 服务地址对探活返回错误状态码：能连上，但不能据此认为配置可用
            var refused = call("POST", "capabilities/check", Map.of("kind", "HTTP", "source", "external", "operation", "/x",
                    "http", Map.of("baseUrl", "http://127.0.0.1:" + refusing.getAddress().getPort())), 200);
            assertTrue(refused.path("warning").asBoolean(), refused::toString);
            assertTrue(refused.path("message").asText().contains("不代表请求路径可用"), refused::toString);
            var missing = call("POST", "capabilities/check", Map.of("kind", "HTTP", "source", "external", "operation", "/x",
                    "http", Map.of("baseUrl", origin, "auth", "bearer", "credentialRef", "NOT_DEFINED")), 400);
            assertTrue(missing.path("message").asText().contains("NOT_DEFINED"), missing::toString);
            var unreachable = call("POST", "capabilities/check", Map.of("kind", "HTTP", "source", "external", "operation", "/x",
                    "http", Map.of("baseUrl", "http://127.0.0.1:1")), 400);
            assertTrue(unreachable.path("message").asText().contains("无法连接"), unreachable::toString);

            // 登记外部 HTTP 能力：记录里只有引用名，凭据值不出现在任何响应里
            var registered = call("POST", "capabilities", Map.of("id", "order_status", "description", "查询订单状态",
                    "kind", "HTTP", "source", "external", "operation", "/api/orders/{{orderId}}?station={{station}}",
                    "http", Map.of("method", "GET", "baseUrl", origin, "auth", "bearer", "credentialRef", "ORDER_API_TOKEN",
                            "pick", "$.data")), 201);
            assertEquals("ORDER_API_TOKEN", registered.at("/http/credentialRef").asText());
            assertFalse(registered.toString().contains("secret-token"), registered::toString);
            assertTrue(registered.path("jdbc").isNull() && registered.path("mcp").isNull(), registered::toString);
            var reserved = call("POST", "capabilities", Map.of("id", "order_status", "description", "x", "kind", "HTTP",
                    "source", "external", "operation", "/x", "http", Map.of("baseUrl", origin, "headers", Map.of("Authorization", "x"))), 400);
            assertTrue(reserved.path("message").asText().contains("不允许"), reserved::toString);

            // 装配后真实调用：模板参数进入路径和查询串，鉴权头带的是解析后的凭据
            var assembler = context.getBean(ToolAssembler.class);
            Capability orderStatus = context.getBean(CapabilityService.class).require("order_status");
            var pack = new SkillPack("---\nname: t\ndescription: 测试\n---\n测试", Map.of());
            assertEquals(List.of("order_status"), assembler.check(List.of(orderStatus), pack));
            var toolkit = new Toolkit();
            assembler.assemble(List.of(orderStatus), pack).forEach(binding -> binding.register(toolkit));
            var call = ToolUseBlock.builder().id("c1").name("order_status").input(Map.of("orderId", "A 1", "station", "ST-001")).build();
            var result = toolkit.getTool("order_status").callAsync(ToolCallParam.builder().toolUseBlock(call)
                    .input(Map.of("orderId", "A 1", "station", "ST-001")).build()).block(Duration.ofSeconds(5));
            assertNotNull(result);
            assertEquals(ToolResultState.SUCCESS, result.getState(), result::toString);
            assertEquals("{\"no\":\"A-1\",\"station\":\"ST-001\"}", result.getOutput().stream().filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast).map(TextBlock::getText).reduce("", String::concat).strip());
            assertEquals("/api/orders/A%201?station=ST-001 Bearer secret-token", seen.get());

            // 修改：标识、类型和来源不变，描述与取值路径可以改，改完对装配立即生效
            var updated = call("PUT", "capabilities/order_status", Map.of("id", "order_status", "description", "查询订单状态（改）",
                    "kind", "HTTP", "source", "external", "operation", "/api/orders/{{orderId}}?station={{station}}",
                    "http", Map.of("method", "GET", "baseUrl", origin, "auth", "bearer", "credentialRef", "ORDER_API_TOKEN",
                            "pick", "$.data.no")), 200);
            assertEquals("查询订单状态（改）", updated.path("description").asText());
            assertEquals("$.data.no", updated.at("/http/pick").asText());
            var changedKind = call("PUT", "capabilities/order_status", Map.of("id", "order_status", "description", "x",
                    "kind", "JDBC", "source", "external", "operation", "datasource"), 400);
            assertTrue(changedKind.path("message").asText().contains("类型和来源"), changedKind::toString);
            call("PUT", "capabilities/not_registered", Map.of("id", "not_registered", "description", "x",
                    "kind", "HTTP", "source", "external", "operation", "/x"), 404);
            var updatedToolkit = new Toolkit();
            assembler.assemble(List.of(context.getBean(CapabilityService.class).require("order_status")), pack)
                    .forEach(binding -> binding.register(updatedToolkit));
            var updatedInput = Map.<String, Object>of("orderId", "A-1", "station", "ST-001");
            var updatedResult = updatedToolkit.getTool("order_status").callAsync(ToolCallParam.builder()
                    .toolUseBlock(ToolUseBlock.builder().id("c3").name("order_status").input(updatedInput).build())
                    .input(updatedInput).build()).block(Duration.ofSeconds(5));
            assertNotNull(updatedResult);
            assertEquals(ToolResultState.SUCCESS, updatedResult.getState(), updatedResult::toString);
            assertEquals("A-1", updatedResult.getOutput().stream().filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast).map(TextBlock::getText).reduce("", String::concat).strip());

            // 删除：没有被智能体引用的能力可以直接删，重复删除按缺失处理
            call("DELETE", "capabilities/order_status", null, 204);
            call("DELETE", "capabilities/order_status", null, 404);

            // 数据源：连接信息按能力配置，SQL 在登记时校验只读，运行时成为以能力标识命名的工具
            try (var connection = java.sql.DriverManager.getConnection("jdbc:h2:mem:registration-test;DB_CLOSE_DELAY=-1", "sa", "")) {
                connection.createStatement().execute("CREATE TABLE expense (dept VARCHAR(32), amount DECIMAL(10,2))");
                connection.createStatement().execute("INSERT INTO expense VALUES ('A', 12.5), ('B', 7.25)");
            }
            var jdbcCheck = call("POST", "capabilities/check", Map.of("kind", "JDBC", "source", "external", "operation", "datasource",
                    "jdbc", Map.of("url", "jdbc:h2:mem:registration-test;DB_CLOSE_DELAY=-1", "username", "sa",
                            "sql", "SELECT dept, amount FROM expense WHERE amount > :min ORDER BY dept")), 200);
            assertTrue(jdbcCheck.path("message").asText().startsWith("连接成功"), jdbcCheck::toString);
            assertTrue(jdbcCheck.path("message").asText().contains("参数：min"), jdbcCheck::toString);
            var write = call("POST", "capabilities", Map.of("id", "expense_query", "description", "按金额查部门费用", "kind", "JDBC",
                    "source", "external", "operation", "datasource", "jdbc", Map.of("url", "jdbc:h2:mem:registration-test;DB_CLOSE_DELAY=-1",
                            "username", "sa", "sql", "DELETE FROM expense")), 400);
            assertTrue(write.path("message").asText().contains("只读"), write::toString);
            var embedded = call("POST", "capabilities", Map.of("id", "expense_query", "description", "按金额查部门费用", "kind", "JDBC",
                    "source", "external", "operation", "datasource", "jdbc", Map.of("url",
                            "jdbc:h2:mem:registration-test;DB_CLOSE_DELAY=-1;password=leak", "username", "sa")), 400);
            assertTrue(embedded.path("message").asText().contains("内嵌密码"), embedded::toString);
            call("POST", "capabilities", Map.of("id", "expense_query", "description", "按金额查部门费用", "kind", "JDBC",
                    "source", "external", "operation", "datasource", "jdbc", Map.of("url", "jdbc:h2:mem:registration-test;DB_CLOSE_DELAY=-1",
                            "username", "sa", "sql", "SELECT dept, amount FROM expense WHERE amount > :min ORDER BY dept",
                            "paramTypes", Map.of("min", "number"))), 201);
            Capability expense = context.getBean(CapabilityService.class).require("expense_query");
            assertEquals(List.of("db_list_tables", "db_describe_table", "expense_query"), assembler.check(List.of(expense), pack));
            var dbToolkit = new Toolkit();
            assembler.assemble(List.of(expense), pack).forEach(binding -> binding.register(dbToolkit));
            var dbCall = ToolUseBlock.builder().id("c2").name("expense_query").input(Map.of("min", "10")).build();
            var dbResult = dbToolkit.getTool("expense_query").callAsync(ToolCallParam.builder().toolUseBlock(dbCall)
                    .input(Map.of("min", "10")).build()).block(Duration.ofSeconds(5));
            assertNotNull(dbResult);
            assertEquals(ToolResultState.SUCCESS, dbResult.getState(), () -> String.valueOf(dbResult.getOutput()));
            assertTrue(dbResult.getOutput().toString().contains("12.5") && !dbResult.getOutput().toString().contains("7.25"), dbResult::toString);

            // 旧格式能力记录（没有连接明细字段）仍可读取，并沿用部署默认连接的语义
            var jdbc = context.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            jdbc.update("INSERT INTO catalog(kind, id, payload, modified_at) VALUES (?, ?, ?, ?)", "capability", "legacy_http",
                    "{\"id\":\"legacy_http\",\"description\":\"旧格式\",\"kind\":\"HTTP\",\"source\":\"external\",\"operation\":\"/old\"}", 1L);
            Capability legacy = context.getBean(CapabilityService.class).require("legacy_http");
            assertEquals("/old", legacy.operation());
            assertNull(legacy.http());
            assertEquals("legacy_http", io.agenthub.server.plugin.CapabilityConnections.toolName(legacy));
        } finally {
            upstream.stop(0);
            refusing.stop(0);
        }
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
