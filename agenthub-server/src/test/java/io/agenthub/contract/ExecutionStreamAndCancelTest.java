package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.server.AgentHubApplication;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionStreamAndCancelTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void streamsDemoRunEventsUntilDone(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=", "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            String runId = call(api, "POST", "runs", Map.of("agentId", "production-demo", "task", "ST-001 报表"), 202)
                    .path("id").asText();

            var req = HttpRequest.newBuilder(api.resolve("runs/" + runId + "/stream"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Accept", "text/event-stream")
                    .GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, resp.statusCode());
            assertTrue(resp.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));
            String body = resp.body();
            assertTrue(body.contains("event:done"), body);
            assertTrue(body.contains("SUCCEEDED"), body);
            assertTrue(body.contains("128.50"), body);
        }
    }

    @Test
    void cancelsSlowRunningExecutionAndKeepsCancelledStatus(@TempDir Path workspace) throws Exception {
        var releaseLatch = new CountDownLatch(1);
        var modelEntered = new CountDownLatch(1);
        var mockModel = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockModel.createContext("/v1/chat/completions", exchange -> {
            modelEntered.countDown();
            try (exchange) {
                releaseLatch.await(5, TimeUnit.SECONDS);
                byte[] reply = """
                        {"id":"chatcmpl-slow","choices":[{"index":0,"message":{"role":"assistant","content":"late reply"},
                        "finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // 客户端已取消中断连接
            }
        });
        mockModel.start();
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=http://127.0.0.1:" + mockModel.getAddress().getPort(),
                "--agenthub.model-api-key=test-key",
                "--agenthub.workspace=" + workspace,
                "--agenthub.http-origin=", "--agenthub.query.url=", "--agenthub.mcp-endpoint=",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            String runId = call(api, "POST", "runs", Map.of("agentId", "production-demo", "task", "慢任务"), 202)
                    .path("id").asText();
            assertTrue(modelEntered.await(5, TimeUnit.SECONDS), "模型调用未在时限内开始");

            var cancelled = call(api, "POST", "runs/" + runId + "/cancel", null, 200);
            assertEquals("CANCELLED", cancelled.path("status").asText(), cancelled::toString);
            // 二次取消终态任务应返回 400
            call(api, "POST", "runs/" + runId + "/cancel", null, 400);

            // 即使上游慢响应随后结束，最终状态仍须保持 CANCELLED
            releaseLatch.countDown();
            Thread.sleep(250);
            var after = call(api, "GET", "runs/" + runId, null, 200);
            assertEquals("CANCELLED", after.path("status").asText(), after::toString);
        } finally {
            releaseLatch.countDown();
            mockModel.stop(0);
        }
    }

    private JsonNode call(URI api, String method, String path, Object body, int expected) throws Exception {
        var req = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        var resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(expected, resp.statusCode(), resp::body);
        return resp.body().isBlank() ? json.createObjectNode() : json.readTree(resp.body());
    }
}
