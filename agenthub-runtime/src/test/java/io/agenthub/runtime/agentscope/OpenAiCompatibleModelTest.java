package io.agenthub.runtime.agentscope;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ToolSchema;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiCompatibleModelTest {
    @Test
    void postsOpenAiMessagesAndParsesToolCalls() throws Exception {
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
            ChatResponse response = model.stream(messages, List.of(schema), null).blockLast(java.time.Duration.ofSeconds(5));
            assertNotNull(response);
            assertEquals("tool_calls", response.getFinishReason());
            var use = (ToolUseBlock) response.getContent().getFirst();
            assertEquals("production_by_station", use.getName());
            assertEquals("ST-001", use.getInput().get("station"));
            assertNotNull(response.getUsage());
            assertEquals(120, response.getUsage().getInputTokens());
            assertEquals(35, response.getUsage().getOutputTokens());
            assertEquals(155, response.getUsage().getTotalTokens());

            var request = new com.fasterxml.jackson.databind.ObjectMapper().readTree(received.get());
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
                            .blockLast(java.time.Duration.ofSeconds(5)));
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
