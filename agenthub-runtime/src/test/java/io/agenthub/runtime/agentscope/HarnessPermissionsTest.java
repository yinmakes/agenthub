package io.agenthub.runtime.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.runtime.tool.ReadOnlyTool;
import io.agenthub.runtime.tool.mcp.McpToolAdapter;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.Toolkit;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** MCP 工具在 SDK 里默认需要审批；无人值守的运行按工具名放行，其他工具的判定不变。 */
class HarnessPermissionsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void mcpToolsAreAllowedWhileOtherToolsKeepTheirOwnDecision() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::reply);
        server.start();
        var toolkit = new Toolkit();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
            McpToolAdapter.binding("report", endpoint, "get_station", "").register(toolkit);
            ReadOnlyTool.binding("plain", "普通只读工具", List.of(), input -> "ok").register(toolkit);

            var context = HarnessRuntime.permissions(toolkit);
            assertEquals(Set.of("mcp_report-get_station"), context.getAllowRules().keySet());
            assertFalse(context.getAllowRules().containsKey("execute"));

            var sandboxContext = HarnessRuntime.permissions(toolkit, true);
            assertEquals(Set.of("mcp_report-get_station", "execute"), sandboxContext.getAllowRules().keySet());

            var mcpTool = (ToolBase) toolkit.getTool("mcp_report-get_station");
            var allowed = new PermissionEngine(context).checkPermission(mcpTool, Map.of()).block();
            assertNotNull(allowed);
            assertEquals(PermissionBehavior.ALLOW, allowed.getBehavior(), allowed::toString);

            // 没有放行规则时，同一个 MCP 工具仍然停在审批上
            var asked = new PermissionEngine(PermissionContextState.builder().build())
                    .checkPermission(mcpTool, Map.of()).block();
            assertNotNull(asked);
            assertEquals(PermissionBehavior.ASK, asked.getBehavior(), asked::toString);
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
                case "tools/list" -> Map.of("tools", List.of(tool("get_station")));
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
