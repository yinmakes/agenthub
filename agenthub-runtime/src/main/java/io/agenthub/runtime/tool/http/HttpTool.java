package io.agenthub.runtime.tool.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.runtime.tool.Parameter;
import io.agenthub.runtime.tool.ReadOnlyTool;
import io.agenthub.runtime.tool.ToolBinding;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class HttpTool {
    private static final int MAX_BODY_BYTES = 32000;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(RunPolicy.TOOL_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PICK_STEP = Pattern.compile("\\.?([^.\\[\\]]+)|\\[(\\d+)]");
    private static final Function<Exception, String> FAILED = e -> "HTTP 调用失败：" + e.getMessage();

    private HttpTool() {}

    /** 同源 GET，查询串为 {@code 参数名=值}。 */
    public static ToolBinding binding(String name, String description, Parameter parameter, URI base, String path, String token) {
        URI endpoint = base.resolve(path);
        if (!path.startsWith("/") || path.startsWith("//") || path.contains("\\")
                || !base.getRawAuthority().equals(endpoint.getRawAuthority()) || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null) {
            throw new IllegalArgumentException("HTTP 工具需要同源的绝对路径");
        }
        return ReadOnlyTool.binding(name, description, List.of(parameter), input -> {
            String value = (String) input.get(parameter.name());
            URI uri = URI.create(endpoint + "?" + URLEncoder.encode(parameter.name(), StandardCharsets.UTF_8)
                    + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
            var request = HttpRequest.newBuilder(uri).timeout(RunPolicy.TOOL_TIMEOUT).GET();
            if (!token.isBlank()) request.header("Authorization", "Bearer " + token);
            var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
                byte[] bytes = body.readNBytes(32001);
                if (bytes.length > 32000) throw new IOException("响应超过长度限制");
                return new String(bytes, StandardCharsets.UTF_8);
            }
        });
    }

    /**
     * 按 {@link HttpRequestSpec} 装配的模板化请求。参数来自模板里的 {@code {{参数名}}}，
     * 鉴权以一个请求头的形式传入；响应为 2xx 时按取值路径截取后交给模型。
     */
    public static ToolBinding binding(String name, String description, HttpRequestSpec spec,
                                      String authHeader, String authValue) {
        HttpRequestSpec request = spec.normalized();
        if (authHeader != null && !authHeader.isBlank()) {
            if (!authHeader.matches("[A-Za-z0-9-]{1,64}") || authValue == null || authValue.matches("(?s).*[\\r\\n].*")) {
                throw new IllegalArgumentException("鉴权请求头无效");
            }
        }
        return ReadOnlyTool.binding(name, description, request.parameters(), input -> send(request, authHeader, authValue, input), FAILED);
    }

    /** 探活：向服务地址发一个 HEAD，返回状态码；连接失败抛出异常。服务不实现 HEAD（405 / 501）时改用 GET 再试一次。 */
    public static int probe(URI base, String authHeader, String authValue) throws IOException, InterruptedException {
        int status = probe("HEAD", base, authHeader, authValue);
        return status == 405 || status == 501 ? probe("GET", base, authHeader, authValue) : status;
    }

    private static int probe(String method, URI base, String authHeader, String authValue) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(base).timeout(RunPolicy.TOOL_TIMEOUT).method(method, HttpRequest.BodyPublishers.noBody());
        if (authHeader != null && !authHeader.isBlank()) request.header(authHeader, authValue);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static String send(HttpRequestSpec spec, String authHeader, String authValue, Map<String, Object> input) throws Exception {
        String path = HttpRequestSpec.render(spec.path(), input,
                value -> URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"));
        URI endpoint = spec.base().resolve(path);
        if (!spec.base().getRawAuthority().equals(endpoint.getRawAuthority()) || endpoint.getRawFragment() != null) {
            throw new IOException("请求路径越出了服务地址");
        }
        var request = HttpRequest.newBuilder(endpoint).timeout(RunPolicy.TOOL_TIMEOUT);
        boolean typed = false;
        for (var header : spec.headers().entrySet()) {
            String value = HttpRequestSpec.render(header.getValue(), input, raw -> raw);
            if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                throw new IOException("请求头取值包含非法换行符");
            }
            request.header(header.getKey(), value);
            typed |= header.getKey().equalsIgnoreCase("Content-Type");
        }
        if (authHeader != null && !authHeader.isBlank()) request.header(authHeader, authValue);
        var body = HttpRequest.BodyPublishers.noBody();
        if (!"GET".equals(spec.method()) && spec.bodyTemplate() != null) {
            body = HttpRequest.BodyPublishers.ofString(HttpRequestSpec.render(spec.bodyTemplate(), input, HttpRequestSpec::jsonString),
                    StandardCharsets.UTF_8);
            if (!typed) request.header("Content-Type", "application/json");
        }
        request.method(spec.method(), body);
        var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IOException("HTTP " + response.statusCode());
            byte[] bytes = stream.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) throw new IOException("响应超过长度限制");
            String text = new String(bytes, StandardCharsets.UTF_8);
            return spec.pick() == null ? text : pick(text, spec.pick());
        }
    }

    /** 从 JSON 响应中按 {@code $.a.b[0].c} 取值；标量返回文本，对象和数组返回 JSON。 */
    static String pick(String json, String path) throws IOException {
        JsonNode node = JSON.readTree(json);
        String expression = path.strip().replaceAll("^\\$\\s*", "");
        if (expression.isEmpty() && !path.strip().equals("$")) {
            throw new IOException("取值路径无效：" + path);
        }
        Matcher matcher = PICK_STEP.matcher(expression);
        int end = 0;
        while (matcher.find()) {
            if (matcher.start() != end || node == null) throw new IOException("取值路径无效：" + path);
            end = matcher.end();
            node = matcher.group(1) != null ? node.get(matcher.group(1)) : node.get(Integer.parseInt(matcher.group(2)));
        }
        if (end != expression.length()) throw new IOException("取值路径无效：" + path);
        if (node == null) throw new IOException("响应中没有 " + path);
        return node.isValueNode() ? node.asText() : node.toString();
    }
}
