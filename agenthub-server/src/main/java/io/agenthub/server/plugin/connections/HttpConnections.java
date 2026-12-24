package io.agenthub.server.plugin.connections;

import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.http.HttpRequestSpec;
import io.agenthub.runtime.tool.http.HttpTool;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.credential.SecretVault;
import io.agenthub.server.plugin.CapabilityConnections;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService.HttpDetail;
import io.agenthub.server.security.OutboundGuard;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * HTTP 能力单元。能力可以自带服务地址、方法、请求头与模板（{@link HttpDetail}），
 * 也可以只登记同源路径、沿用部署默认来源。凭据支持 {@link SecretVault} 加密保存或引用部署环境变量。
 */
@Component
public class HttpConnections {
    private static final String DEMO_PATH = "/api/demo/report";
    private static final String API_KEY_HEADER = "X-API-Key";
    private static final String SECRET_PREFIX = "capability:";

    private final URI origin;
    private final String token;
    private final Environment environment;
    private final RuntimeCredentials credentials;
    private final SecretVault secretVault;
    private final OutboundGuard outboundGuard;

    HttpConnections(RuntimeCredentials credentials, SecretVault secretVault, OutboundGuard outboundGuard,
                    Environment environment,
                    @Value("${agenthub.http-origin}") String origin) {
        this.origin = Connections.optionalUri(origin);
        this.token = credentials.httpToken();
        this.environment = environment;
        this.credentials = credentials;
        this.secretVault = secretVault;
        this.outboundGuard = outboundGuard;
    }

    public boolean configured() {
        return origin != null;
    }

    /** 校验并构造工具；演示路径指向本机服务的 /api/demo/report。 */
    public ToolBinding binding(Capability capability) {
        return binding(capability, null);
    }

    public ToolBinding binding(Capability capability, String explicitSecret) {
        if ("demo".equals(capability.source()) && DEMO_PATH.equals(capability.operation())) {
            int port = environment.getRequiredProperty("local.server.port", Integer.class);
            return HttpTool.binding(capability.id(), capability.description(), Parameters.STATION,
                    URI.create("http://127.0.0.1:" + port), capability.operation(), "");
        }
        if (!"external".equals(capability.source())) throw new IllegalArgumentException("无效的 HTTP 来源或路径");
        if (capability.http() == null) {
            if (origin == null) throw new IllegalArgumentException("尚未填写服务地址，也未配置部署默认 HTTP 来源（AGENTHUB_HTTP_ORIGIN）");
            return HttpTool.binding(capability.id(), capability.description(), Parameters.STATION, origin,
                    capability.operation(), token);
        }
        String[] auth = auth(capability.id(), capability.http(), explicitSecret);
        return HttpTool.binding(capability.id(), capability.description(), spec(capability), auth[0], auth[1]);
    }

    /** 登记前的检查：配置合规、凭据可解析，并向服务地址探活一次。 */
    public CapabilityConnections.Check check(Capability capability, String explicitSecret) {
        if (!"external".equals(capability.source())) return CapabilityConnections.Check.ok("使用内置演示数据，无需连接。");
        if (capability.http() == null) {
            if (origin == null) throw new IllegalArgumentException("请填写服务地址");
            HttpTool.binding("check", "检查", Parameters.STATION, origin, capability.operation(), token);
            return CapabilityConnections.Check.ok("使用部署默认 HTTP 来源 " + origin + "。");
        }
        String[] auth = auth(capability.id(), capability.http(), explicitSecret);
        HttpRequestSpec spec = spec(capability);
        HttpTool.binding("check", "检查", spec, auth[0], auth[1]);
        int status;
        try {
            status = HttpTool.probe(spec.base(), auth[0], auth[1]);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("配置有效，但无法连接服务：" + e.getMessage());
        }
        String parameters = describeParameters(spec);
        // 探活只请求服务地址本身，路径里的参数还没有取值；状态码不理想时不能当作配置可用。
        return status < 400
                ? CapabilityConnections.Check.ok("配置有效，服务可达（HTTP " + status + "）。" + parameters)
                : new CapabilityConnections.Check("服务地址有响应，但返回 HTTP " + status
                        + "；这只说明地址可达，不代表请求路径可用。" + parameters, true);
    }

    private HttpRequestSpec spec(Capability capability) {
        HttpDetail detail = capability.http();
        URI base = Connections.optionalUri(detail.baseUrl());
        if (base == null) throw new IllegalArgumentException("请填写 HTTP 服务地址，例如 https://report.example.com");
        outboundGuard.checkHttpUri(base, "HTTP");
        return new HttpRequestSpec(detail.method(), base, capability.operation(), detail.headers(),
                detail.bodyTemplate(), detail.pick());
    }

    /** 按鉴权方式解析凭据，返回"鉴权头名、取值"。 */
    private String[] auth(String capabilityId, HttpDetail detail, String explicitSecret) {
        String auth = detail.auth() == null || detail.auth().isBlank() ? "none" : detail.auth().toLowerCase(Locale.ROOT);
        String secret = resolveSecret(capabilityId, detail, explicitSecret, "none".equals(auth));
        switch (auth) {
            case "none" -> {
                if (!secret.isEmpty()) throw new IllegalArgumentException("鉴权方式为「无」时不应填写密钥或凭据引用名");
                return new String[] {"", ""};
            }
            case "bearer" -> {
                if (secret.isEmpty()) throw new IllegalArgumentException("Bearer 鉴权需要输入密钥或填写凭据引用名");
                return new String[] {"Authorization", "Bearer " + secret};
            }
            case "apikey" -> {
                if (secret.isEmpty()) throw new IllegalArgumentException("API Key 鉴权需要输入密钥或填写凭据引用名");
                return new String[] {API_KEY_HEADER, secret};
            }
            default -> throw new IllegalArgumentException("不支持的鉴权方式：" + detail.auth() + "，可选 none、bearer、apikey");
        }
    }

    private String resolveSecret(String capabilityId, HttpDetail detail, String explicitSecret, boolean authNone) {
        if (explicitSecret != null && !explicitSecret.isBlank()) {
            return explicitSecret.strip();
        }
        if (authNone) {
            return detail.hasSecret() ? "<saved>" : credentials.resolve(detail.credentialRef(), "HTTP");
        }
        if (detail.hasSecret()) {
            return secretVault.get(SECRET_PREFIX + capabilityId)
                    .orElseThrow(() -> new IllegalStateException("已保存的 HTTP 密钥不存在，请重新编辑该能力并输入密钥"));
        }
        return credentials.resolve(detail.credentialRef(), "HTTP");
    }

    private static String describeParameters(HttpRequestSpec spec) {
        List<String> names = spec.parameters().stream().map(parameter -> parameter.name()).toList();
        return names.isEmpty() ? "模板中没有参数，工具不需要输入。" : "工具参数：" + String.join("、", names) + "。";
    }
}
