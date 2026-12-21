package io.agenthub.runtime.tool.http;

import com.sun.net.httpserver.HttpServer;
import io.agenthub.runtime.tool.Parameter;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HttpToolTest {
    @Test
    void looksUpAnOrderUsingItsOwnParameterAndValidation() throws Exception {
        var received = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/orders", exchange -> {
            try (exchange) {
                received.set(exchange.getRequestURI().getRawQuery());
                byte[] body = "found".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var toolkit = new Toolkit();
            var parameter = new Parameter("orderId", "订单编号", Pattern.compile("ORD-[0-9]+"), "订单编号无效");
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            HttpTool.binding("lookup", "查询订单", parameter, origin, "/orders", "").register(toolkit);
            var tool = toolkit.getTool("lookup");
            for (var input : java.util.List.of(Map.<String,Object>of("station", "ST-001"),
                    Map.<String,Object>of("orderId", "wrong"))) {
                var invalid = tool.callAsync(call(input)).block(Duration.ofSeconds(3));
                assertNotNull(invalid);
                assertNotEquals(ToolResultState.SUCCESS, invalid.getState());
                assertNull(received.get());
            }
            var valid = tool.callAsync(call(Map.of("orderId", "ORD-123"))).block(Duration.ofSeconds(3));
            assertNotNull(valid);
            assertEquals(ToolResultState.SUCCESS, valid.getState());
            assertEquals("orderId=ORD-123", received.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void templatedRequestSubstitutesParametersAndPicksTheResponse() throws Exception {
        var received = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/orders/", exchange -> {
            try (exchange) {
                received.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath() + " | "
                        + exchange.getRequestHeaders().getFirst("Authorization") + " | "
                        + exchange.getRequestHeaders().getFirst("X-Request-Id") + " | "
                        + exchange.getRequestHeaders().getFirst("Content-Type") + " | "
                        + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] body = "{\"data\":{\"items\":[{\"no\":\"ORD-123\"}]},\"meta\":{\"count\":1}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var spec = new HttpRequestSpec("POST", origin, "/orders/{{orderId}}",
                    Map.of("X-Request-Id", "req-{{orderId}}"), "{\"note\":\"{{note}}\"}", "$.data.items[0].no");
            assertEquals(List.of("orderId", "note"), spec.parameters().stream().map(Parameter::name).toList());
            var toolkit = new Toolkit();
            HttpTool.binding("lookup", "查询订单", spec, "Authorization", "Bearer secret").register(toolkit);
            var tool = toolkit.getTool("lookup");
            String note = "a \"quoted\" line\nwith \\ slash";
            var valid = tool.callAsync(call(Map.of("orderId", "ORD-123", "note", note))).block(Duration.ofSeconds(3));
            assertNotNull(valid);
            assertEquals(ToolResultState.SUCCESS, valid.getState(), valid::toString);
            assertEquals("ORD-123", valid.getOutput().stream().filter(io.agentscope.core.message.TextBlock.class::isInstance)
                    .map(io.agentscope.core.message.TextBlock.class::cast).map(io.agentscope.core.message.TextBlock::getText)
                    .reduce("", String::concat).strip());
            assertTrue(received.get().startsWith("POST /orders/ORD-123 | Bearer secret | req-ORD-123 | application/json | "), received::toString);
            assertTrue(received.get().endsWith("{\"note\":\"" + HttpRequestSpec.jsonString(note) + "\"}"), received::toString);
            var missing = tool.callAsync(call(Map.of("orderId", "ORD-123"))).block(Duration.ofSeconds(3));
            assertNotNull(missing);
            assertNotEquals(ToolResultState.SUCCESS, missing.getState());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeFallsBackToGetWhenTheServiceRefusesHead() throws Exception {
        var methods = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/no-head", exchange -> {
            try (exchange) {
                methods.add(exchange.getRequestMethod());
                exchange.sendResponseHeaders("HEAD".equals(exchange.getRequestMethod()) ? 405 : 200, -1);
            }
        });
        server.createContext("/missing", exchange -> {
            try (exchange) {
                methods.add(exchange.getRequestMethod());
                exchange.sendResponseHeaders(404, -1);
            }
        });
        server.start();
        try {
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals(200, HttpTool.probe(origin.resolve("/no-head"), null, null));
            assertEquals(List.of("HEAD", "GET"), methods);
            methods.clear();
            assertEquals(404, HttpTool.probe(origin.resolve("/missing"), null, null));
            assertEquals(List.of("HEAD"), methods);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsUnsafeConfiguration() {
        var origin = URI.create("http://127.0.0.1:1");
        assertThrows(IllegalArgumentException.class, () -> new HttpRequestSpec("DELETE", origin, "/x", Map.of(), null, null).validate());
        assertThrows(IllegalArgumentException.class, () -> new HttpRequestSpec("GET", origin, "//evil/x", Map.of(), null, null).validate());
        assertThrows(IllegalArgumentException.class, () -> new HttpRequestSpec("GET", origin, "/x", Map.of("Authorization", "x"), null, null).validate());
        assertThrows(IllegalArgumentException.class, () -> new HttpRequestSpec("GET", origin, "/x", Map.of("X-A", "a\r\nb"), null, null).validate());
        assertThrows(IllegalArgumentException.class, () -> HttpTool.binding("t", "t",
                new HttpRequestSpec("GET", origin, "/x", Map.of(), null, null), "X-Api Key", "v"));
    }

    @Test
    void rejectsHeaderCrlfInjectionAndMalformedPickPath() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> {
            try (exchange) {
                byte[] body = "{\"data\":\"v\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var toolkit = new Toolkit();
            var spec = new HttpRequestSpec("GET", origin, "/ok", Map.of("X-Tag", "{{tag}}"), null, "$.data");
            HttpTool.binding("lookup", "测试", spec, "", "").register(toolkit);
            var injected = toolkit.getTool("lookup").callAsync(call(Map.of("tag", "a\r\nX-Evil: 1"))).block(Duration.ofSeconds(3));
            assertNotNull(injected);
            assertNotEquals(ToolResultState.SUCCESS, injected.getState());
            assertTrue(injected.getOutput().toString().contains("换行符"), injected::toString);
            assertThrows(java.io.IOException.class, () -> HttpTool.pick("{\"data\":\"v\"}", "$.data@@@"));
            assertThrows(java.io.IOException.class, () -> HttpTool.pick("{\"data\":\"v\"}", "   "));
            assertEquals("{\"data\":\"v\"}", HttpTool.pick("{\"data\":\"v\"}", "$"));
        } finally {
            server.stop(0);
        }
    }

    private static ToolCallParam call(Map<String, Object> input) {
        var use = ToolUseBlock.builder().id("lookup-1").name("lookup").input(input).build();
        return ToolCallParam.builder().toolUseBlock(use).input(input).build();
    }
}
