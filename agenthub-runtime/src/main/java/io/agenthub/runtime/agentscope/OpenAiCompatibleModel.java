package io.agenthub.runtime.agentscope;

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
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Flux;

/**
 * OpenAI 兼容的对话模型，走 {@code POST /v1/chat/completions}，适用于 vLLM 等自部署服务。
 */
public final class OpenAiCompatibleModel implements Model {
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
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
        return Flux.just(complete(messages, tools));
    }

    private ChatResponse complete(List<Msg> messages, List<ToolSchema> tools) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", modelName);
        body.put("messages", openAiMessages(messages));
        if (tools != null && !tools.isEmpty()) body.put("tools", openAiTools(tools));
        long startNanos = System.nanoTime();
        HttpResponse<String> response;
        try {
            var request = HttpRequest.newBuilder(endpoint).timeout(RunPolicy.RUN_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), java.nio.charset.StandardCharsets.UTF_8))
                    .build();
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("模型服务连接失败：" + endpoint.getHost(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型调用被中断", e);
        }
        double elapsedSeconds = Math.max(0.0, (System.nanoTime() - startNanos) / 1_000_000_000.0);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("模型服务返回 " + response.statusCode()
                    + "：" + response.body().replaceAll("\\s+", " ").substring(0, Math.min(300, response.body().length())));
        }
        try {
            return parse(json.readTree(response.body()), elapsedSeconds);
        } catch (IOException e) {
            throw new IllegalStateException("模型响应无法解析", e);
        }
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
            return json.readValue(arguments.isBlank() ? "{}" : arguments,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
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
            return json.writeValueAsString(value == null ? Map.of() : value);
        } catch (IOException e) {
            throw new IllegalStateException("模型请求无法组装", e);
        }
    }
}
