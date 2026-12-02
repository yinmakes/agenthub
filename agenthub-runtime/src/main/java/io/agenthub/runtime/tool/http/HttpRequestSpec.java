package io.agenthub.runtime.tool.http;

import io.agenthub.runtime.tool.Parameter;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一个按模板描述的只读 HTTP 请求。路径、请求头取值和请求体中的 {@code {{参数名}}} 由模型传入的文本替换：
 * 路径里的值做 URL 编码，请求体里的值做 JSON 字符串转义。凭据不放在这里，由调用方以鉴权头的形式传入。
 *
 * @param method        GET、POST 或 PUT
 * @param base          服务地址，只能是无内嵌凭据、无查询串的 HTTP(S) 地址
 * @param path          同源绝对路径，可带查询串
 * @param headers       固定请求头，取值可含占位符
 * @param bodyTemplate  请求体模板，仅 POST / PUT 使用
 * @param pick          响应取值路径，如 {@code $.data.items[0]}；为空时返回整个响应体
 */
public record HttpRequestSpec(String method, URI base, String path, Map<String, String> headers,
                              String bodyTemplate, String pick) {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z][A-Za-z0-9_]{0,31})\\s*}}");
    private static final Set<String> RESERVED_HEADERS = Set.of("host", "content-length", "connection",
            "transfer-encoding", "upgrade", "expect", "authorization", "te", "trailer", "keep-alive");

    public HttpRequestSpec {
        headers = headers == null ? Map.of() : headers;
    }

    /** 模板里引用的全部参数，顺序即模型看到的顺序；每个参数按通用文本规则校验。 */
    public List<Parameter> parameters() {
        var names = new LinkedHashSet<String>();
        for (String template : List.of(path == null ? "" : path, bodyTemplate == null ? "" : bodyTemplate)) names.addAll(placeholderNames(template));
        for (String value : headers.values()) names.addAll(placeholderNames(value));
        return names.stream().map(name -> new Parameter(name, "请求参数 " + name,
                Pattern.compile("(?s)[^\\u0000]{1,2000}"), "参数 " + name + " 无效")).toList();
    }

    /** 登记与装配时调用：方法、路径、请求头和模板长度都必须合规。 */
    public void validate() {
        String upper = method == null ? "GET" : method.toUpperCase(java.util.Locale.ROOT);
        if (!List.of("GET", "POST", "PUT").contains(upper)) {
            throw new IllegalArgumentException("HTTP 工具只支持 GET、POST 或 PUT");
        }
        if (base == null || path == null || !path.startsWith("/") || path.startsWith("//") || path.contains("\\")) {
            throw new IllegalArgumentException("HTTP 工具需要服务地址和以 / 开头的同源路径");
        }
        if (path.length() > 2000) throw new IllegalArgumentException("请求路径不能超过 2000 字符");
        if (headers.size() > 20) throw new IllegalArgumentException("请求头不能超过 20 个");
        for (var header : headers.entrySet()) {
            String name = header.getKey();
            if (name == null || !name.matches("[A-Za-z0-9-]{1,64}") || RESERVED_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException("请求头 " + name + " 不允许；鉴权请使用鉴权方式配置");
            }
            if (header.getValue() == null || header.getValue().length() > 2000 || header.getValue().matches("(?s).*[\\r\\n].*")) {
                throw new IllegalArgumentException("请求头 " + name + " 的取值无效");
            }
        }
        if (bodyTemplate != null && bodyTemplate.length() > 16000) throw new IllegalArgumentException("请求体模板不能超过 16000 字符");
        if (pick != null && pick.length() > 300) throw new IllegalArgumentException("响应取值路径不能超过 300 字符");
    }

    /** 校验配置合法后返回自身的规范化副本：方法大写、空白字段视为空。 */
    public HttpRequestSpec normalized() {
        validate();
        var copy = new java.util.LinkedHashMap<String, String>();
        headers.forEach((name, value) -> copy.put(name.strip(), value == null ? "" : value));
        return new HttpRequestSpec((method == null ? "GET" : method).toUpperCase(java.util.Locale.ROOT), base, path.strip(),
                Map.copyOf(copy), blank(bodyTemplate) ? null : bodyTemplate, blank(pick) ? null : pick.strip());
    }

    static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    static Set<String> placeholderNames(String template) {
        var names = new LinkedHashSet<String>();
        Matcher matcher = PLACEHOLDER.matcher(template == null ? "" : template);
        while (matcher.find()) names.add(matcher.group(1));
        return names;
    }

    /** 把模板里的占位符替换为参数值；没有参数的模板原样返回。 */
    static String render(String template, Map<String, Object> input, UnaryOperator<String> encode) {
        if (template == null || template.isEmpty()) return "";
        return PLACEHOLDER.matcher(template).replaceAll(match -> Matcher.quoteReplacement(
                encode.apply(String.valueOf(input.getOrDefault(match.group(1), "")))));
    }

    /** 请求体里的值按 JSON 字符串规则转义，避免引号或换行破坏结构。 */
    static String jsonString(String value) {
        var out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(ch < 0x20 ? String.format("\\u%04x", (int) ch) : ch);
            }
        }
        return out.toString();
    }
}
