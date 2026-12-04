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
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

/** MCP 接入：从服务发现工具、登记其中一个工具、装配后真实调用，再修改工具与删除能力。 */
class McpRegistrationTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private URI api;

    @Test
    void mcpToolsAreDiscoveredRegisteredCalledAndRemoved(@TempDir Path workspace) throws Exception {
        var mcp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mcp.createContext("/mcp", this::reply);
        mcp.start();
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--MCP_TEST_TOKEN=secret-mcp", "--spring.datasource.username=sa",
                "--spring.datasource.password=", "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            String endpoint = "http://127.0.0.1:" + mcp.getAddress().getPort() + "/mcp";

            // 发现：按表单里填的地址列出服务提供的工具
            var discovered = call("GET", "capabilities/mcp-tools?endpoint="
                    + URLEncoder.encode(endpoint, StandardCharsets.UTF_8), null, 200);
            var names = new ArrayList<String>();
            discovered.forEach(node -> names.add(node.asText()));
            assertEquals(List.of("get_station", "other_tool"), names);

            // 测试连接：没选工具时只报告数量；选了工具要确认它真实存在
            var counted = call("POST", "capabilities/check", Map.of("kind", "MCP", "source", "external",
                    "operation", "", "mcp", Map.of("endpoint", endpoint)), 200);
            assertTrue(counted.path("message").asText().contains("2 个工具"), counted::toString);
            assertFalse(counted.path("warning").asBoolean(), counted::toString);
            var chosen = call("POST", "capabilities/check", Map.of("kind", "MCP", "source", "external",
                    "operation", "get_station", "mcp", Map.of("endpoint", endpoint)), 200);
            assertTrue(chosen.path("message").asText().contains("get_station"), chosen::toString);
            var unknown = call("POST", "capabilities/check", Map.of("kind", "MCP", "source", "external",
                    "operation", "not_a_tool", "mcp", Map.of("endpoint", endpoint)), 400);
            assertTrue(unknown.path("message").asText().contains("有效工具"), unknown::toString);

            // 登记：保留前缀与来源受限；记录里只有地址和凭据引用名
            call("POST", "capabilities", Map.of("id", "mcp_report", "description", "x", "kind", "MCP",
                    "source", "external", "operation", "get_station", "mcp", Map.of("endpoint", endpoint)), 400);
            var demoSource = call("POST", "capabilities", Map.of("id", "report_mcp", "description", "x", "kind", "MCP",
                    "source", "demo", "operation", "get_station"), 400);
            assertTrue(demoSource.path("message").asText().contains("MCP 来源"), demoSource::toString);
            var unreachable = call("POST", "capabilities", Map.of("id", "broken_mcp", "description", "x", "kind", "MCP",
                    "source", "external", "operation", "get_station", "mcp", Map.of("endpoint", "http://127.0.0.1:1/mcp")), 400);
            assertTrue(unreachable.path("message").asText().contains("MCP"), unreachable::toString);
            var registered = call("POST", "capabilities", Map.of("id", "report_mcp", "description", "查询站点信息",
                    "kind", "MCP", "source", "external", "operation", "get_station",
                    "mcp", Map.of("endpoint", endpoint, "credentialRef", "MCP_TEST_TOKEN")), 201);
            assertEquals(endpoint, registered.at("/mcp/endpoint").asText());
            assertEquals("MCP_TEST_TOKEN", registered.at("/mcp/credentialRef").asText());
            assertFalse(registered.toString().contains("secret-mcp"), registered::toString);

            // 装配：只出现选中的那个工具，工具名带能力标识前缀，调用真实经过 MCP 服务
            var assembler = context.getBean(ToolAssembler.class);
            var capabilities = context.getBean(CapabilityService.class);
            Capability report = capabilities.require("report_mcp");
            var pack = new SkillPack("---\nname: t\ndescription: 测试\n---\n测试", Map.of());
            String alias = "mcp_report_mcp-get_station";
            assertEquals(List.of(alias), assembler.check(List.of(report), pack));
            var toolkit = new Toolkit();
            try {
                assembler.assemble(List.of(report), pack).forEach(binding -> binding.register(toolkit));
                assertEquals(Set.of(alias), toolkit.getToolNames());
                var result = toolkit.getTool(alias).callAsync(ToolCallParam.builder()
                        .toolUseBlock(ToolUseBlock.builder().id("c1").name(alias).input(Map.of()).build())
                        .input(Map.of()).build()).block(Duration.ofSeconds(5));
                assertNotNull(result);
                // AgentScope 的 MCP 工具返回的块状态是 RUNNING（运行时记为"已返回"并按成功处理），不是 SUCCESS
                assertTrue(List.of(ToolResultState.SUCCESS, ToolResultState.RUNNING).contains(result.getState()), result::toString);
                assertTrue(result.getOutput().toString().contains("MCP service responded"), result::toString);
            } finally {
                toolkit.closeMcpClients();
            }

            // 修改：换成另一个工具，工具名随之变化；类型和来源仍然不能改
            var updated = call("PUT", "capabilities/report_mcp", Map.of("id", "report_mcp", "description", "查询站点信息",
                    "kind", "MCP", "source", "external", "operation", "other_tool",
                    "mcp", Map.of("endpoint", endpoint, "credentialRef", "MCP_TEST_TOKEN")), 200);
            assertEquals("other_tool", updated.path("operation").asText());
            assertEquals(List.of("mcp_report_mcp-other_tool"),
                    assembler.check(List.of(capabilities.require("report_mcp")), pack));
            var changedKind = call("PUT", "capabilities/report_mcp", Map.of("id", "report_mcp", "description", "x",
                    "kind", "HTTP", "source", "external", "operation", "/x"), 400);
            assertTrue(changedKind.path("message").asText().contains("类型和来源"), changedKind::toString);

            // 删除：没有智能体引用时可以直接删，重复删除按缺失处理
            call("DELETE", "capabilities/report_mcp", null, 204);
            call("DELETE", "capabilities/report_mcp", null, 404);
        } finally {
            mcp.stop(0);
        }
    }

    private void reply(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode request = json.readTree(exchange.getRequestBody());
            if (!request.has("id")) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            Object result = switch (request.path("method").asText()) {
                case "initialize" -> Map.of("protocolVersion", request.path("params").path("protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "test-reports", "version", "1"));
                case "tools/list" -> Map.of("tools", List.of(tool("get_station"), tool("other_tool")));
                case "tools/call" -> Map.of("content", List.of(Map.of("type", "text", "text", "MCP service responded")));
                default -> Map.of();
            };
            byte[] response = json.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private static Map<String, Object> tool(String name) {
        return Map.of("name", name, "description", "Report fixture",
                "inputSchema", Map.of("type", "object", "properties", Map.of()));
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
