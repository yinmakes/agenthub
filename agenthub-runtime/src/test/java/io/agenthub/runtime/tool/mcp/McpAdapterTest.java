package io.agenthub.runtime.tool.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class McpAdapterTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void discoversToolsAndOnlyBindsTheSelectedOne() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::reply);
        server.start();
        var toolkit = new Toolkit();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
            assertEquals(List.of("get_station", "other_tool"), McpToolAdapter.discover(endpoint, ""));
            McpToolAdapter.binding("report", endpoint, "get_station", "").register(toolkit);
            String alias = McpToolAdapter.mcpToolName("report", "get_station");
            assertEquals(java.util.Set.of(alias), toolkit.getToolNames());
            var call = ToolUseBlock.builder().id("call-1").name(alias).input(Map.of()).build();
            var result = toolkit.getTool(alias).callAsync(ToolCallParam.builder().toolUseBlock(call)
                    .input(Map.of()).build()).block(Duration.ofSeconds(5));
            assertNotNull(result);
            // MCP 工具返回的块状态是 RUNNING（运行时记为"已返回"并按成功处理），不是 SUCCESS
            assertTrue(List.of(ToolResultState.SUCCESS, ToolResultState.RUNNING).contains(result.getState()), result::toString);
            assertTrue(result.getOutput().toString().contains("MCP service responded"));
        } finally {
            toolkit.closeMcpClients();
            server.stop(0);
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
}
