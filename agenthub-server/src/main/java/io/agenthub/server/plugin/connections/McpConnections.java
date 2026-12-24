package io.agenthub.server.plugin.connections;

import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.mcp.McpToolAdapter;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.credential.SecretVault;
import io.agenthub.server.plugin.CapabilityConnections;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService.McpDetail;
import io.agenthub.server.security.OutboundGuard;
import java.net.URI;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * MCP 能力单元：一个 Streamable HTTP 服务，能力登记时从中选一个工具。协议细节由官方 SDK 实现；
 * 服务地址与令牌可按能力填写（支持 {@link SecretVault} 加密保存或引用环境变量），不填时沿用部署默认服务。
 */
@Component
public class McpConnections {
    private static final String SECRET_PREFIX = "capability:";

    private final URI endpoint;
    private final String token;
    private final RuntimeCredentials credentials;
    private final SecretVault secretVault;
    private final OutboundGuard outboundGuard;

    McpConnections(RuntimeCredentials credentials, SecretVault secretVault, OutboundGuard outboundGuard,
                   @Value("${agenthub.mcp-endpoint}") String endpoint) {
        this.endpoint = Connections.optionalUri(endpoint);
        this.token = credentials.mcpToken();
        this.credentials = credentials;
        this.secretVault = secretVault;
        this.outboundGuard = outboundGuard;
    }

    public boolean configured() {
        return endpoint != null;
    }

    /** 页面"发现工具"用：按表单里填写的地址和令牌列出工具；两者为空时用部署默认服务。 */
    public List<String> discover(String endpoint, String credentialRef, String explicitSecret) {
        URI target = Connections.optionalUri(endpoint);
        if (target != null) {
            outboundGuard.checkHttpUri(target, "MCP");
        } else {
            target = Connections.requireEndpoint(this.endpoint, "MCP");
        }
        String resolved;
        if (explicitSecret != null && !explicitSecret.isBlank()) {
            resolved = explicitSecret.strip();
        } else if (credentialRef != null && !credentialRef.isBlank()) {
            resolved = credentials.resolve(credentialRef, "MCP");
        } else {
            resolved = token;
        }
        return McpToolAdapter.discover(target, resolved);
    }

    public List<String> discover(Capability capability, String explicitSecret) {
        return McpToolAdapter.discover(endpoint(capability), token(capability, explicitSecret));
    }

    public ToolBinding binding(Capability capability) {
        return McpToolAdapter.binding(capability.id(), endpoint(capability), capability.operation(), token(capability, null));
    }

    /** 校验能力能落到一个真实存在的 MCP 工具上。 */
    public void validate(Capability capability, String explicitSecret) {
        if (!discover(capability, explicitSecret).contains(capability.operation())) {
            throw new IllegalArgumentException("请从 MCP 工具列表选择一个有效工具");
        }
    }

    public CapabilityConnections.Check check(Capability capability, String explicitSecret) {
        int count = discover(capability, explicitSecret).size();
        return CapabilityConnections.Check.ok("连接成功，服务提供 " + count + " 个工具"
                + (count == 0 ? "。" : "，请在发现结果中选择要登记的工具。"));
    }

    private URI endpoint(Capability capability) {
        McpDetail detail = capability.mcp();
        URI target = detail == null ? null : Connections.optionalUri(detail.endpoint());
        if (target != null) {
            outboundGuard.checkHttpUri(target, "MCP");
            return target;
        }
        return Connections.requireEndpoint(endpoint, "MCP");
    }

    private String token(Capability capability, String explicitSecret) {
        if (explicitSecret != null && !explicitSecret.isBlank()) {
            return explicitSecret.strip();
        }
        McpDetail detail = capability.mcp();
        if (detail != null && detail.hasSecret()) {
            return secretVault.get(SECRET_PREFIX + capability.id())
                    .orElseThrow(() -> new IllegalStateException("已保存的 MCP 令牌不存在，请重新编辑该能力并输入令牌"));
        }
        return detail != null && detail.credentialRef() != null && !detail.credentialRef().isBlank()
                ? credentials.resolve(detail.credentialRef(), "MCP") : token;
    }

    public static String toolName(String alias, String tool) {
        return McpToolAdapter.mcpToolName(alias, tool);
    }
}
