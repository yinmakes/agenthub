package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.server.AgentHubApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private URI api;

    @Test
    void publishedRunsUseTheBoundVersionAndDraftTrialsOnlyReceiveDemoTools(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--agenthub.dashscope-key=",
                "--agenthub.model-base-url=",
                "--agenthub.workspace=" + workspace, "--agenthub.http-origin=http://127.0.0.1:1",
                "--agenthub.query.url=", "--agenthub.mcp-endpoint=", "--spring.datasource.username=sa",
                "--spring.datasource.password=", "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var jdbc = context.getBean(JdbcTemplate.class);
            jdbc.update("INSERT INTO catalog(kind, id, payload, modified_at) VALUES (?, ?, ?, ?)",
                    "run", "historical", """
                    {"id":"historical","status":"SUCCEEDED","task":"old","createdAt":"2026-01-01T00:00:00Z",
                     "spec":null,"trace":[],"model":"DEMO","output":"保留原值","error":null}
                    """, 1L);
            assertEquals("保留原值", call("GET", "runs/historical", null, 200).path("output").asText());
            assertEquals("资源不存在", call("GET", "runs/missing", null, 404).path("message").asText());

            String original = "---\nname: check-report\ndescription: 报表复核\n---\n核对原始产量";
            call("POST", "skills", Map.of("markdown", original), 201);
            String release = call("POST", "skills/check-report/publish", null, 201).path("id").asText();
            String edited = original + "\n展示新草稿";
            call("PUT", "skills/check-report", Map.of("markdown", edited), 200);
            call("POST", "capabilities", Map.of("id", "external_read", "kind", "HTTP", "source", "external",
                    "description", "测试连接", "operation", "/test"), 201);
            String agent = call("POST", "agents", Map.of("name", "验收", "instructions", "生成报表",
                    "releaseId", release, "capabilityIds", List.of("production_by_station", "preview_report",
                    "external_read")), 201).path("id").asText();

            var published = run(Map.of("agentId", agent, "task", "ST-001 报表"));
            assertEquals(original, published.at("/spec/release/pack/markdown").asText());
            assertEquals(release, published.at("/spec/release/id").asText());
            assertEquals(3, published.at("/spec/tools").size());
            assertTrue(published.path("output").asText().contains("128.50"));
            var trial = run(Map.of("agentId", agent, "task", "ST-002 报表", "draftName", "check-report"));
            assertEquals(edited, trial.at("/spec/release/pack/markdown").asText());
            var allowed = trial.at("/spec/tools");
            assertEquals(2, allowed.size());
            allowed.forEach(tool -> assertEquals("demo", tool.path("source").asText()));
            assertTrue(trial.path("output").asText().contains("95.75"));

            // 数据源路径：技能包携带查询定义，Agent 绑定数据源能力后，查询在运行时变成工具
            var sqlRun = run(Map.of("agentId", "production-sql-demo", "task", "查询 ST-002 的产量"));
            assertEquals("production-sql-demo", sqlRun.at("/spec/agent/id").asText());
            assertEquals("datasource", sqlRun.at("/spec/tools/0/operation").asText());
            assertTrue(sqlRun.path("trace").toString().contains("production_by_station"), sqlRun::toString);
            assertTrue(sqlRun.path("output").asText().contains("95.75"), sqlRun::toString);

            // 技能定义了查询却没有数据源、或绑定两个数据源，都在创建 Agent 时拒绝
            var noSource = call("POST", "agents", Map.of("name", "缺数据源", "instructions", "查产量",
                    "releaseId", "station-production-v1", "capabilityIds", List.of("preview_report")), 400);
            assertTrue(noSource.path("message").asText().contains("数据源"), noSource::toString);
            call("POST", "capabilities", Map.of("id", "another_db", "kind", "JDBC", "source", "demo",
                    "description", "第二个数据源", "operation", "datasource"), 201);
            var twoSources = call("POST", "agents", Map.of("name", "两个数据源", "instructions", "查产量",
                    "releaseId", "station-production-v1", "capabilityIds", List.of("production_db", "another_db")), 400);
            assertTrue(twoSources.path("message").asText().contains("最多绑定一个数据源"), twoSources::toString);
        }
    }

    private JsonNode run(Map<String, String> body) throws Exception {
        String id = call("POST", "runs", body, 202).path("id").asText();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            var run = call("GET", "runs/" + id, null, 200);
            if (!List.of("QUEUED", "RUNNING").contains(run.path("status").asText())) {
                assertEquals("SUCCEEDED", run.path("status").asText(), run::toString);
                return run;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("未在时限内完成任务 " + id);
    }

    private JsonNode call(String method, String path, Object body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response::body);
        return json.readTree(response.body());
    }
}
