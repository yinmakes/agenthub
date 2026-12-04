package io.agenthub.server.plugin.connections;

import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.mcp.McpToolAdapter;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.plugin.CapabilityConnections;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService.McpDetail;
import java.net.URI;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * MCP 能力单元：一个 Streamable HTTP 服务，能力登记时从中选一个工具。协议细节由官方 SDK 实现；
 * 服务地址与令牌引用可以按能力填写，不填时沿用部署默认服务。
 */
@Component
public class McpConnections {
    private final URI endpoint;
    private final String token;
    private final RuntimeCredentials credentials;

    McpConnections(RuntimeCredentials credentials, @Value("${agenthub.mcp-endpoint}") String endpoint) {
        this.endpoint = Connections.optionalUri(endpoint);
        this.token = credentials.mcpToken();
        this.credentials = credentials;
    }

    public boolean configured() {
        return endpoint != null;
    }

    /** 页面"发现工具"用：按表单里填写的地址和令牌引用列出工具；两者为空时用部署默认服务。 */
    public List<String> discover(String endpoint, String credentialRef) {
        URI target = Connections.optionalUri(endpoint);
        if (target == null) target = Connections.requireEndpoint(this.endpoint, "MCP");
        return McpToolAdapter.discover(target, credentialRef == null || credentialRef.isBlank() ? token : credentials.resolve(credentialRef, "MCP"));
    }

    public List<String> discover(Capability capability) {
        return McpToolAdapter.discover(endpoint(capability), token(capability));
    }

    public ToolBinding binding(Capability capability) {
        return McpToolAdapter.binding(capability.id(), endpoint(capability), capability.operation(), token(capability));
    }

    /** 校验能力能落到一个真实存在的 MCP 工具上。 */
    public void validate(Capability capability) {
        if (!discover(capability).contains(capability.operation())) throw new IllegalArgumentException("请从 MCP 工具列表选择一个有效工具");
    }

    public CapabilityConnections.Check check(Capability capability) {
        int count = discover(capability).size();
        return CapabilityConnections.Check.ok("连接成功，服务提供 " + count + " 个工具"
                + (count == 0 ? "。" : "，请在发现结果中选择要登记的工具。"));
    }

    private URI endpoint(Capability capability) {
        McpDetail detail = capability.mcp();
        URI target = detail == null ? null : Connections.optionalUri(detail.endpoint());
        return target != null ? target : Connections.requireEndpoint(endpoint, "MCP");
    }

    private String token(Capability capability) {
        McpDetail detail = capability.mcp();
        return detail != null && detail.credentialRef() != null && !detail.credentialRef().isBlank()
                ? credentials.resolve(detail.credentialRef(), "MCP") : token;
    }

    public static String toolName(String alias, String tool) {
        return McpToolAdapter.mcpToolName(alias, tool);
    }
}
