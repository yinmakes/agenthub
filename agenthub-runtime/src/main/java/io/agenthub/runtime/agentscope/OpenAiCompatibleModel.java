package io.agenthub.runtime.agentscope;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agenthub.runtime.policy.RunPolicy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

/**
 * OpenAI 兼容的对话模型，走 {@code POST /v1/chat/completions}（优先 SSE 流式），适用于 vLLM 等自部署服务。
 * 若服务端不支持 {@code stream_options} 则自动去掉该参数重试一次；若返回非流式 JSON 则回退为整包解析。
 */
public final class OpenAiCompatibleModel implements Model {
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final URI endpoint;
    private final String apiKey;
    private final String modelName;

    public OpenAiCompatibleModel(String baseUrl, String completionsPath, String apiKey, String modelName) {
        if (baseUrl == null || baseUrl.isBlank()) throw new IllegalArgumentException("缺少模型服务地址");
        String base = baseUrl.strip().replaceAll("/+$", "");
        String path = completionsPath == null || completionsPath.isBlank() ? "/v1/chat/completions" : completionsPath.strip();
        this.endpoint = URI.create(base + (path.startsWith("/") ? path : "/" + path));
        this.apiKey = apiKey == null ? "" : apiKey;
        this.modelName = modelName;
    }

    @Override
    public String getModelName() {
        return modelName;
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return Flux.create(sink -> executeStream(messages, tools, sink));
    }

    private void executeStream(List<Msg> messages, List<ToolSchema> tools, FluxSink<ChatResponse> sink) {
        long startNanos = System.nanoTime();
        var bodyRef = new AtomicReference<InputStream>();
        sink.onCancel(() -> closeQuietly(bodyRef.getAndSet(null)));
        try {
            HttpResponse<InputStream> response = send(messages, tools, true);
            if ((response.statusCode() == 400 || response.statusCode() == 422)) {
                String errBody = readSnippet(response.body(), 2000);
                if (errBody.toLowerCase(Locale.ROOT).contains("stream_options")) {
                    response = send(messages, tools, false);
                } else {
                    sink.error(statusError(response.statusCode(), errBody));
                    return;
                }
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String errBody = readSnippet(response.body(), 300);
                sink.error(statusError(response.statusCode(), errBody));
                return;
            }
            InputStream stream = response.body();
            bodyRef.set(stream);
            String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            try (stream) {
                if (contentType.contains("text/event-stream")) {
                    readSse(stream, startNanos, sink);
                } else {
                    String raw = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                    double elapsedSeconds = elapsedSeconds(startNanos);
                    if (!sink.isCancelled()) {
                        sink.next(parse(JSON.readTree(raw), elapsedSeconds));
                        sink.complete();
                    }
                }
            } finally {
                bodyRef.compareAndSet(stream, null);
            }
        } catch (IOException e) {
            if (sink.isCancelled()) return;
            sink.error(new IllegalStateException("模型服务连接失败：" + endpoint.getHost(), e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (!sink.isCancelled()) {
                sink.error(new IllegalStateException("模型调用被中断", e));
            }
        } catch (RuntimeException e) {
            if (!sink.isCancelled()) {
                sink.error(e);
            }
        }
    }

    private HttpResponse<InputStream> send(List<Msg> messages, List<ToolSchema> tools, boolean includeUsage)
            throws IOException, InterruptedException {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", modelName);
        body.put("messages", openAiMessages(messages));
        body.put("stream", true);
        if (includeUsage) {
            body.put("stream_options", Map.of("include_usage", true));
        }
        if (tools != null && !tools.isEmpty()) body.put("tools", openAiTools(tools));
        var request = HttpRequest.newBuilder(endpoint).timeout(RunPolicy.RUN_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream, application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private void readSse(InputStream stream, long startNanos, FluxSink<ChatResponse> sink) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        String responseId = UUID.randomUUID().toString();
        String finishReason = null;
        ChatUsage latestUsage = null;
        boolean emittedText = false;
        var toolCalls = new LinkedHashMap<Integer, ToolCallBuffer>();
        int lastToolIndex = -1;

        String line;
        while ((line = reader.readLine()) != null) {
            if (sink.isCancelled() || Thread.currentThread().isInterrupted()) return;
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith(":") || !trimmed.startsWith("data:")) continue;
            String data = trimmed.substring(5).strip();
            if (data.isEmpty()) continue;
            if ("[DONE]".equals(data)) break;

            JsonNode root = JSON.readTree(data);
            if (root.hasNonNull("id")) {
                responseId = root.path("id").asText(responseId);
            }
            ChatUsage chunkUsage = parseUsage(root.path("usage"), elapsedSeconds(startNanos));
            if (chunkUsage != null) {
                latestUsage = chunkUsage;
            }
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) continue;
            JsonNode choice = choices.get(0);
            if (choice.hasNonNull("finish_reason")) {
                String reason = choice.path("finish_reason").asText("");
                if (!reason.isBlank()) finishReason = reason;
            }
            JsonNode delta = choice.path("delta");
            if (delta.isMissingNode() || delta.isNull()) continue;

            if (delta.hasNonNull("content")) {
                String text = delta.path("content").asText("");
                if (!text.isEmpty()) {
                    emittedText = true;
                    sink.next(ChatResponse.builder()
                            .id(responseId)
                            .content(List.of(TextBlock.builder().text(text).build()))
                            .build());
                }
            }

            JsonNode deltaCalls = delta.path("tool_calls");
            if (deltaCalls.isArray() && !deltaCalls.isEmpty()) {
                for (JsonNode call : deltaCalls) {
                    int index;
                    if (call.has("index") && call.get("index").canConvertToInt()) {
                        index = call.get("index").asInt();
                    } else if (call.hasNonNull("id") || lastToolIndex < 0) {
                        index = lastToolIndex + 1;
                    } else {
                        index = lastToolIndex;
                    }
                    lastToolIndex = Math.max(lastToolIndex, index);
                    ToolCallBuffer buffer = toolCalls.computeIfAbsent(index, k -> new ToolCallBuffer());
                    if (call.hasNonNull("id")) {
                        String id = call.path("id").asText("");
                        if (!id.isEmpty()) buffer.id = id;
                    }
                    JsonNode fn = call.path("function");
                    if (fn.isObject()) {
                        if (fn.hasNonNull("name")) {
                            buffer.name.append(fn.path("name").asText(""));
                        }
                        if (fn.hasNonNull("arguments")) {
                            buffer.arguments.append(fn.path("arguments").asText(""));
                        }
                    }
                }
            }
        }

        if (sink.isCancelled()) return;
        ChatResponse.Builder finalBuilder = ChatResponse.builder().id(responseId);
        if (!toolCalls.isEmpty()) {
            List<ContentBlock> blocks = new ArrayList<>(toolCalls.size());
            for (ToolCallBuffer buffer : toolCalls.values()) {
                String id = (buffer.id == null || buffer.id.isBlank()) ? UUID.randomUUID().toString() : buffer.id;
                String name = buffer.name.toString();
                Map<String, Object> input = readArguments(buffer.arguments.toString());
                blocks.add(new ToolUseBlock(id, name, input));
            }
            finalBuilder.content(blocks).finishReason(finishReason != null ? finishReason : "tool_calls");
        } else {
            finalBuilder.content(emittedText ? List.of() : List.of(TextBlock.builder().text("").build()))
                    .finishReason(finishReason != null ? finishReason : "stop");
        }
        if (latestUsage != null) finalBuilder.usage(latestUsage);
        sink.next(finalBuilder.build());
        sink.complete();
    }

    private ChatResponse parse(JsonNode root, double elapsedSeconds) {
        JsonNode message = root.path("choices").path(0).path("message");
        List<ContentBlock> content = new ArrayList<>();
        JsonNode calls = message.path("tool_calls");
        boolean toolCalls = calls.isArray() && !calls.isEmpty();
        if (toolCalls) {
            for (JsonNode call : calls) {
                String id = call.path("id").asText(null);
                String name = call.path("function").path("name").asText(null);
                Map<String, Object> input = readArguments(call.path("function").path("arguments").asText("{}"));
                content.add(new ToolUseBlock(id != null ? id : UUID.randomUUID().toString(), name, input));
            }
        } else {
            content.add(TextBlock.builder().text(message.path("content").asText("")).build());
        }
        ChatResponse.Builder builder = ChatResponse.builder()
                .id(root.path("id").asText(UUID.randomUUID().toString()))
                .content(content)
                .finishReason(toolCalls ? "tool_calls" : "stop");
        ChatUsage usage = parseUsage(root.path("usage"), elapsedSeconds);
        if (usage != null) builder.usage(usage);
        return builder.build();
    }

    private static IllegalStateException statusError(int statusCode, String body) {
        String compact = (body == null ? "" : body).replaceAll("\\s+", " ");
        return new IllegalStateException("模型服务返回 " + statusCode
                + "：" + compact.substring(0, Math.min(300, compact.length())));
    }

    private static String readSnippet(InputStream stream, int maxChars) throws IOException {
        if (stream == null) return "";
        try (stream) {
            byte[] bytes = stream.readAllBytes();
            String text = new String(bytes, StandardCharsets.UTF_8);
            return text.length() > maxChars ? text.substring(0, maxChars) : text;
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) {
            // 取消流式响应时忽略关闭异常。
        }
    }

    private static double elapsedSeconds(long startNanos) {
        return Math.max(0.0, (System.nanoTime() - startNanos) / 1_000_000_000.0);
    }

    private static ChatUsage parseUsage(JsonNode usage, double elapsedSeconds) {
        if (usage == null || !usage.isObject()) return null;
        if (!usage.has("prompt_tokens") && !usage.has("completion_tokens") && !usage.has("total_tokens")) {
            return null;
        }
        int inputTokens = usage.path("prompt_tokens").asInt(0);
        int outputTokens = usage.path("completion_tokens").asInt(0);
        int cachedTokens = usage.path("prompt_tokens_details").path("cached_tokens").asInt(0);
        int reasoningTokens = usage.path("completion_tokens_details").path("reasoning_tokens").asInt(0);
        return new ChatUsage(inputTokens, outputTokens, cachedTokens, 0, reasoningTokens, 0, elapsedSeconds);
    }

    private Map<String, Object> readArguments(String arguments) {
        try {
            return JSON.readValue(arguments == null || arguments.isBlank() ? "{}" : arguments, MAP_TYPE);
        } catch (IOException e) {
            throw new IllegalStateException("模型工具参数无法解析", e);
        }
    }

    private List<Map<String, Object>> openAiMessages(List<Msg> messages) {
        var result = new ArrayList<Map<String, Object>>();
        for (Msg message : messages) {
            List<ContentBlock> blocks = message.getContent();
            if (message.getRole() == MsgRole.TOOL) {
                for (ContentBlock block : blocks) {
                    if (block instanceof ToolResultBlock result0) {
                        result.add(toolMessage(result0.getId() != null ? result0.getId() : result0.getName(), text(result0.getOutput())));
                    }
                }
                continue;
            }
            String text = blocks.stream().filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast).map(TextBlock::getText).reduce("", String::concat).strip();
            if (message.getRole() == MsgRole.ASSISTANT) {
                List<ToolUseBlock> uses = blocks.stream().filter(ToolUseBlock.class::isInstance)
                        .map(ToolUseBlock.class::cast).toList();
                if (uses.isEmpty()) {
                    result.add(Map.of("role", "assistant", "content", text));
                } else {
                    List<Map<String, Object>> calls = new ArrayList<>();
                    for (ToolUseBlock use : uses) {
                        calls.add(Map.of("id", use.getId() != null ? use.getId() : use.getName(),
                                "type", "function",
                                "function", Map.of("name", use.getName(), "arguments", write(use.getInput()))));
                    }
                    var entry = new LinkedHashMap<String, Object>();
                    entry.put("role", "assistant");
                    entry.put("content", text.isEmpty() ? null : text);
                    entry.put("tool_calls", calls);
                    result.add(entry);
                }
                continue;
            }
            result.add(Map.of("role", message.getRole() == MsgRole.SYSTEM ? "system" : "user", "content", text));
        }
        return result;
    }

    private static Map<String, Object> toolMessage(String toolCallId, String content) {
        var entry = new LinkedHashMap<String, Object>();
        entry.put("role", "tool");
        entry.put("tool_call_id", toolCallId);
        entry.put("content", content);
        return entry;
    }

    private static String text(List<ContentBlock> blocks) {
        return blocks.stream().filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast).map(TextBlock::getText).reduce("", String::concat);
    }

    private List<Map<String, Object>> openAiTools(List<ToolSchema> tools) {
        var result = new ArrayList<Map<String, Object>>();
        for (ToolSchema tool : tools) {
            var function = new LinkedHashMap<String, Object>();
            function.put("name", tool.getName());
            function.put("description", tool.getDescription() == null ? "" : tool.getDescription());
            function.put("parameters", tool.getParameters() == null ? Map.of("type", "object", "properties", Map.of()) : tool.getParameters());
            result.add(Map.of("type", "function", "function", function));
        }
        return result;
    }

    private String write(Object value) {
        try {
            return JSON.writeValueAsString(value == null ? Map.of() : value);
        } catch (IOException e) {
            throw new IllegalStateException("模型请求无法组装", e);
        }
    }

    private static final class ToolCallBuffer {
        String id;
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
    }
}
