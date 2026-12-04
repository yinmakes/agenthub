package io.agenthub.runtime.tool.mcp;

import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.runtime.tool.ToolBinding;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.List;

public final class McpToolAdapter {
    /** 登记后的 MCP 工具名统一以该前缀开头，用于与其他工具区分。 */
    public static final String MCP_PREFIX = "mcp_";

    private McpToolAdapter() {}

    public static ToolBinding binding(String alias, URI endpoint, String tool, String token) {
        return toolkit -> register(toolkit, alias, endpoint, tool, token);
    }

    public static List<String> discover(URI endpoint, String token) {
        try (var client = mcpClient("probe", endpoint, token)) {
            var tools = client.listTools().block(RunPolicy.TOOL_TIMEOUT);
            return tools == null ? List.of() : tools.stream().map(tool -> tool.name()).sorted().toList();
        }
    }

    private static void register(Toolkit toolkit, String alias, URI endpoint, String tool, String token) {
        var client = mcpClient(alias, endpoint, token);
        try {
            var tools = client.listTools().block(RunPolicy.TOOL_TIMEOUT);
            if (tools == null || tools.stream().noneMatch(candidate -> tool.equals(candidate.name()))) {
                throw new IllegalArgumentException("MCP 服务未提供已选工具");
            }
            toolkit.registration().mcpClient(client).enableTools(List.of(tool))
                    .mcpToolNamePrefix(mcpPrefix(alias)).apply();
        } catch (RuntimeException e) {
            client.close();
            throw e;
        }
    }

    public static String mcpToolName(String alias, String tool) {
        String name = mcpPrefix(alias) + tool;
        if (tool.isBlank() || !name.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("MCP 工具名与能力标识组合后必须为 64 字符以内的字母、数字、下划线或短横线");
        }
        return name;
    }

    private static String mcpPrefix(String alias) {
        return MCP_PREFIX + alias + "-";
    }

    private static McpClientWrapper mcpClient(String name, URI endpoint, String token) {
        var builder = McpClientBuilder.create(name).streamableHttpTransport(endpoint.toString())
                .timeout(RunPolicy.TOOL_TIMEOUT).initializationTimeout(RunPolicy.TOOL_TIMEOUT)
                .customizeStreamableHttpClient(http -> http.connectTimeout(RunPolicy.TOOL_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NEVER));
        if (!token.isBlank()) builder.header("Authorization", "Bearer " + token);
        var client = builder.buildSync();
        try {
            client.initialize().block(RunPolicy.TOOL_TIMEOUT);
            return client;
        } catch (RuntimeException e) {
            client.close();
            throw new IllegalArgumentException("MCP 初始化失败，请检查服务地址和认证配置", e);
        }
    }
}
