package io.agenthub.runtime.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.runtime.api.ConversationTurn;
import io.agenthub.runtime.api.ModelConfig;
import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.runtime.tool.Parameter;
import io.agenthub.runtime.tool.ReadOnlyTool;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class HarnessTraceTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void capturesModelAndToolEventsWithInputOutputAndDuration(@TempDir Path workspace) throws Exception {
        var pack = new SkillPack("""
                ---
                name: production-report
                description: 测试完整轨迹采集。
                ---
                # 生产报表
                1. 使用 production_by_station 查询产量。
                """, Map.of());
        var spec = new RunSpec(workspace, "trace-session", "测试助手", pack, "查询 ST-001");
        var tool = ReadOnlyTool.binding("production_by_station", "按站号查询",
                List.of(new Parameter("station", "站号", Pattern.compile("[A-Za-z0-9_-]{1,32}"), "站号格式无效")),
                input -> "station=" + input.get("station") + ",tons=128.50");
        var events = new ArrayList<RunEvent>();
        var deltas = new ArrayList<String>();
        var runtime = new HarnessRuntime(new AgentScopeModels("", "", "", "", "demo"));

        var result = runtime.execute(spec, List.of(tool), events::add, (replyId, text) -> deltas.add(text));
        assertTrue(result.complete());
        assertNotNull(result.durationMs());
        assertTrue(result.durationMs() >= 0L);
        assertTrue(deltas.size() >= 2, () -> "Expected multi-chunk demo deltas, got: " + deltas);

        assertTrue(events.stream().anyMatch(e -> "MODEL".equals(e.kind())), () -> "Events: " + events);
        var toolEvent = events.stream()
                .filter(e -> "TOOL".equals(e.kind()) && "production_by_station".equals(e.tool()))
                .findFirst().orElseThrow(() -> new AssertionError("Missing tool event: " + events));
        assertNotNull(toolEvent.durationMs(), () -> "All events: " + events);
        assertTrue(toolEvent.input() != null && toolEvent.input().contains("ST-001"), toolEvent::toString);
        assertTrue(toolEvent.output() != null && toolEvent.output().contains("128.50"), toolEvent::toString);
        assertEquals("SUCCESS", toolEvent.status());
    }

    @Test
    void forwardsHistoryAndStreamsDeltasWithUsage(@TempDir Path workspace) throws Exception {
        var received = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String sse = """
                        data: {"id":"chat-hist-1","choices":[{"index":0,"delta":{"role":"assistant","content":"ST-001 的"}}]}

                        data: {"id":"chat-hist-1","choices":[{"index":0,"delta":{"content":"趋势已生成。"},"finish_reason":"stop"}]}

                        data: {"id":"chat-hist-1","choices":[],"usage":{"prompt_tokens":60,"completion_tokens":12,"total_tokens":72}}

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
            var pack = new SkillPack("""
                    ---
                    name: chat-history-test
                    description: 测试多轮历史与流式输出。
                    ---
                    # 多轮测试
                    直接回答即可。
                    """, Map.of());
            var modelConfig = new ModelConfig("OPENAI", "mock-qwen", "",
                    "http://127.0.0.1:" + server.getAddress().getPort(), "/v1/chat/completions", "test-key");
            var spec = new RunSpec(workspace, "hist-session", "数据分析助手", pack, "那它最近 7 天趋势呢？")
                    .withModel(modelConfig)
                    .withHistory(List.of(
                            ConversationTurn.user("帮我看一下 ST-001 产量"),
                            ConversationTurn.assistant("ST-001 总产量为 820 吨。")));
            var events = new ArrayList<RunEvent>();
            var deltas = new ArrayList<String>();
            var runtime = new HarnessRuntime(new AgentScopeModels("", "", "", "", "demo"));

            var result = runtime.execute(spec, List.of(), events::add, (replyId, text) -> deltas.add(text));
            assertTrue(result.complete());
            assertEquals("ST-001 的趋势已生成。", result.output());
            assertEquals(60, result.inputTokens());
            assertEquals(12, result.outputTokens());
            assertEquals(72, result.totalTokens());
            assertTrue(deltas.size() >= 2, () -> "Expected streaming deltas, got: " + deltas);
            assertEquals("ST-001 的趋势已生成。", String.join("", deltas));

            var modelEvent = events.stream()
                    .filter(e -> "MODEL".equals(e.kind()))
                    .findFirst().orElseThrow(() -> new AssertionError("Missing model event: " + events));
            assertEquals("mock-qwen", modelEvent.tool());
            assertEquals("SUCCESS", modelEvent.status());
            assertEquals(60, modelEvent.inputTokens());
            assertEquals(12, modelEvent.outputTokens());
            assertEquals(72, modelEvent.totalTokens());
            assertNotNull(modelEvent.durationMs());
            assertTrue(modelEvent.output() != null && modelEvent.output().contains("ST-001 的趋势已生成。"),
                    modelEvent::toString);

            JsonNode req = JSON.readTree(received.get());
            JsonNode messages = req.path("messages");
            assertEquals(4, messages.size(), () -> "Messages: " + messages);
            assertEquals("system", messages.get(0).path("role").asText());
            assertEquals("user", messages.get(1).path("role").asText());
            assertEquals("帮我看一下 ST-001 产量", messages.get(1).path("content").asText());
            assertEquals("assistant", messages.get(2).path("role").asText());
            assertEquals("ST-001 总产量为 820 吨。", messages.get(2).path("content").asText());
            assertEquals("user", messages.get(3).path("role").asText());
            assertEquals("那它最近 7 天趋势呢？", messages.get(3).path("content").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void capturesParallelToolsErrorsAndCumulativeUsageAcrossTurns(@TempDir Path workspace) throws Exception {
        var turn = new AtomicInteger(0);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String sse = turn.incrementAndGet() == 1 ? """
                        data: {"id":"chat-t1","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call-ok","type":"function","function":{"name":"production_by_station","arguments":"{\\"station\\":\\"ST-001\\"}"}},{"index":1,"id":"call-bad","type":"function","function":{"name":"production_by_station","arguments":"{\\"station\\":\\"BAD!\\"}"}}]},"finish_reason":"tool_calls"}]}

                        data: {"id":"chat-t1","choices":[],"usage":{"prompt_tokens":40,"completion_tokens":15,"total_tokens":55}}

                        data: [DONE]

                        """ : """
                        data: {"id":"chat-t2","choices":[{"index":0,"delta":{"role":"assistant","content":"已完成校验与查询。"},"finish_reason":"stop"}]}

                        data: {"id":"chat-t2","choices":[],"usage":{"prompt_tokens":80,"completion_tokens":10,"total_tokens":90}}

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
            var pack = new SkillPack("""
                    ---
                    name: parallel-tools-test
                    description: 测试并行工具调用、错误状态与多轮 Token 汇总。
                    ---
                    # 并行测试
                    使用 production_by_station 查询产量。
                    """, Map.of());
            var modelConfig = new ModelConfig("OPENAI", "mock-parallel", "",
                    "http://127.0.0.1:" + server.getAddress().getPort(), "/v1/chat/completions", "test-key");
            var spec = new RunSpec(workspace, "parallel-session", "测试助手", pack, "同时查询 ST-001 与 BAD!")
                    .withModel(modelConfig);
            var tool = ReadOnlyTool.binding("production_by_station", "按站号查询",
                    List.of(new Parameter("station", "站号", Pattern.compile("[A-Za-z0-9_-]{1,32}"), "站号格式无效")),
                    input -> "station=" + input.get("station") + ",tons=128.50");
            var events = new ArrayList<RunEvent>();
            var runtime = new HarnessRuntime(new AgentScopeModels("", "", "", "", "demo"));

            var result = runtime.execute(spec, List.of(tool), events::add);
            assertEquals("已完成校验与查询。", result.output());
            assertEquals(120, result.inputTokens());
            assertEquals(25, result.outputTokens());
            assertEquals(145, result.totalTokens());

            var modelEvents = events.stream().filter(e -> "MODEL".equals(e.kind())).toList();
            assertEquals(2, modelEvents.size(), () -> "Model events: " + modelEvents);
            for (RunEvent ev : modelEvents) {
                assertEquals("SUCCESS", ev.status());
                assertNotNull(ev.durationMs());
            }
            assertEquals(40, modelEvents.get(0).inputTokens());
            assertEquals(15, modelEvents.get(0).outputTokens());
            assertEquals(55, modelEvents.get(0).totalTokens());
            assertEquals(80, modelEvents.get(1).inputTokens());
            assertEquals(10, modelEvents.get(1).outputTokens());
            assertEquals(90, modelEvents.get(1).totalTokens());

            var toolEvents = events.stream()
                    .filter(e -> "TOOL".equals(e.kind()) && "production_by_station".equals(e.tool()))
                    .toList();
            assertEquals(2, toolEvents.size(), () -> "Tool events: " + toolEvents);

            var okEvent = toolEvents.stream()
                    .filter(e -> "SUCCESS".equals(e.status()))
                    .findFirst().orElseThrow(() -> new AssertionError("Missing SUCCESS tool event: " + toolEvents));
            assertNotNull(okEvent.callId());
            assertNotNull(okEvent.durationMs());
            assertTrue(okEvent.input() != null && okEvent.input().contains("ST-001"), okEvent::toString);
            assertTrue(okEvent.output() != null && okEvent.output().contains("128.50"), okEvent::toString);

            var errEvent = toolEvents.stream()
                    .filter(e -> "ERROR".equals(e.status()))
                    .findFirst().orElseThrow(() -> new AssertionError("Missing ERROR tool event: " + toolEvents));
            assertNotNull(errEvent.callId());
            assertNotNull(errEvent.durationMs());
            assertTrue(errEvent.input() != null && errEvent.input().contains("BAD!"), errEvent::toString);
            assertTrue(errEvent.output() != null && errEvent.output().contains("站号格式无效"), errEvent::toString);
        } finally {
            server.stop(0);
        }
    }
}
