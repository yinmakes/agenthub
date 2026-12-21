package io.agenthub.runtime.agentscope;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ToolSchema;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiCompatibleModelTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void streamsIncrementalTextDeltasAndTrailingUsage() throws Exception {
        var received = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String sse = """
                        data: {"id":"chatcmpl-stream-1","choices":[{"index":0,"delta":{"role":"assistant","content":"你好"}}]}

                        data: {"id":"chatcmpl-stream-1","choices":[{"index":0,"delta":{"content":"，世界"}}]}

                        data: {"id":"chatcmpl-stream-1","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                        data: {"id":"chatcmpl-stream-1","choices":[],"usage":{"prompt_tokens":18,"completion_tokens":6,"total_tokens":24}}

                        data: [DONE]

                        """;
                byte[] body = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var model = new OpenAiCompatibleModel(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "/v1/chat/completions", "test-key", "qwen-27b");
            List<ChatResponse> chunks = model.stream(
                            List.of(Msg.builder().role(MsgRole.USER).textContent("打个招呼").build()), List.of(), null)
                    .collectList().block(Duration.ofSeconds(5));
            assertNotNull(chunks);
            assertTrue(chunks.size() >= 3, () -> "Expected >= 3 chunks, got " + chunks.size());

            String combined = chunks.stream()
                    .flatMap(c -> c.getContent().stream())
                    .filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast)
                    .map(TextBlock::getText)
                    .reduce("", String::concat);
            assertEquals("你好，世界", combined);

            ChatResponse last = chunks.getLast();
            assertEquals("stop", last.getFinishReason());
            assertNotNull(last.getUsage());
            assertEquals(18, last.getUsage().getInputTokens());
            assertEquals(6, last.getUsage().getOutputTokens());
            assertEquals(24, last.getUsage().getTotalTokens());

            var req = JSON.readTree(received.get());
            assertTrue(req.path("stream").asBoolean());
            assertTrue(req.path("stream_options").path("include_usage").asBoolean());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void assemblesFragmentedStreamingToolCalls() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String sse = """
                        data: {"id":"chatcmpl-tool-1","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call-9","type":"function","function":{"name":"production_","arguments":"{\\"sta"}}]}}]}

                        data: {"id":"chatcmpl-tool-1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"tion","arguments":"tion\\":\\"ST-00"}}]}}]}

                        data: {"id":"chatcmpl-tool-1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"2\\"}"}}]},"finish_reason":"tool_calls"}]}

                        data: {"id":"chatcmpl-tool-1","choices":[],"usage":{"prompt_tokens":42,"completion_tokens":15,"total_tokens":57}}

                        data: [DONE]

                        """;
                byte[] body = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var model = new OpenAiCompatibleModel(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "/v1/chat/completions", "test-key", "qwen-27b");
            ChatResponse last = model.stream(
                            List.of(Msg.builder().role(MsgRole.USER).textContent("查 ST-002").build()), List.of(), null)
                    .blockLast(Duration.ofSeconds(5));
            assertNotNull(last);
            assertEquals("tool_calls", last.getFinishReason());
            assertEquals(1, last.getContent().size());
            var use = (ToolUseBlock) last.getContent().getFirst();
            assertEquals("call-9", use.getId());
            assertEquals("production_tion", use.getName());
            assertEquals("ST-002", use.getInput().get("station"));
            assertNotNull(last.getUsage());
            assertEquals(57, last.getUsage().getTotalTokens());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesWithoutStreamOptionsWhenRejected() throws Exception {
        var attempts = new AtomicInteger(0);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int attempt = attempts.incrementAndGet();
                if (attempt == 1 && raw.contains("stream_options")) {
                    byte[] err = "{\"error\":\"Unknown parameter: stream_options\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(400, err.length);
                    exchange.getResponseBody().write(err);
                    return;
                }
                assertFalse(raw.contains("stream_options"));
                String sse = """
                        data: {"id":"chatcmpl-retry","choices":[{"index":0,"delta":{"content":"兼容成功"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """;
                byte[] body = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var model = new OpenAiCompatibleModel(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "/v1/chat/completions", "k", "m");
            List<ChatResponse> chunks = model.stream(
                            List.of(Msg.builder().role(MsgRole.USER).textContent("hi").build()), List.of(), null)
                    .collectList().block(Duration.ofSeconds(5));
            assertEquals(2, attempts.get());
            String text = chunks.stream()
                    .flatMap(c -> c.getContent().stream())
                    .filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast)
                    .map(TextBlock::getText)
                    .reduce("", String::concat);
            assertEquals("兼容成功", text);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void postsOpenAiMessagesAndParsesToolCallsFallbackJson() throws Exception {
        var received = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] body = """
                        {"id":"chatcmpl-1","choices":[{"index":0,"message":{"role":"assistant","content":null,
                        "tool_calls":[{"id":"call-1","type":"function",
                        "function":{"name":"production_by_station","arguments":"{\\"station\\":\\"ST-001\\"}"}}]},
                        "finish_reason":"tool_calls"}],
                        "usage":{"prompt_tokens":120,"completion_tokens":35,"total_tokens":155}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var model = new OpenAiCompatibleModel(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "/v1/chat/completions", "test-key", "qwen-27b");
            assertEquals("qwen-27b", model.getModelName());
            var schema = ToolSchema.builder().name("production_by_station")
                    .description("查询产量").parameters(Map.of("type", "object")).build();
            var messages = List.of(
                    Msg.builder().role(MsgRole.SYSTEM).textContent("系统指令").build(),
                    Msg.builder().role(MsgRole.USER).textContent("生成 ST-001 报表").build());
            ChatResponse response = model.stream(messages, List.of(schema), null).blockLast(Duration.ofSeconds(5));
            assertNotNull(response);
            assertEquals("tool_calls", response.getFinishReason());
            var use = (ToolUseBlock) response.getContent().getFirst();
            assertEquals("production_by_station", use.getName());
            assertEquals("ST-001", use.getInput().get("station"));
            assertNotNull(response.getUsage());
            assertEquals(120, response.getUsage().getInputTokens());
            assertEquals(35, response.getUsage().getOutputTokens());
            assertEquals(155, response.getUsage().getTotalTokens());

            var request = JSON.readTree(received.get());
            assertEquals("Bearer test-key", authorization.get());
            assertEquals("qwen-27b", request.path("model").asText());
            assertEquals("系统指令", request.path("messages").get(0).path("content").asText());
            assertEquals("function", request.path("tools").get(0).path("type").asText());
            assertEquals("production_by_station", request.path("tools").get(0).path("function").path("name").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsServerErrorWithBodyDetail() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                byte[] body = "{\"error\":\"模型过载\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var model = new OpenAiCompatibleModel(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "/v1/chat/completions", "key", "qwen-27b");
            var e = assertThrows(IllegalStateException.class,
                    () -> model.stream(List.of(Msg.builder().role(MsgRole.USER).textContent("hi").build()), List.of(), null)
                            .blockLast(Duration.ofSeconds(5)));
            assertTrue(e.getMessage().contains("503"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void constructorRejectsMissingBaseUrl() {
        assertThrows(IllegalArgumentException.class, () -> new OpenAiCompatibleModel("", null, "key", "m"));
    }
}
