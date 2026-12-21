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
            // 总览接口只返回草稿摘要，正文通过按需接口获取
            var studio = call("GET", "studio", null, 200);
            for (var draftSummary : studio.path("drafts")) {
                assertTrue(draftSummary.path("pack").isMissingNode(), draftSummary::toString);
                if ("check-report".equals(draftSummary.path("name").asText())) {
                    assertEquals("报表复核", draftSummary.path("description").asText());
                }
            }
            assertEquals(edited, call("GET", "skills/check-report", null, 200).at("/pack/markdown").asText());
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
            assertTrue(sqlRun.path("durationMs").isNumber(), sqlRun::toString);
            assertTrue(sqlRun.path("trace").toString().contains("MODEL"), sqlRun::toString);
            boolean hasDetailedTool = false;
            for (var ev : sqlRun.path("trace")) {
                if ("TOOL".equals(ev.path("kind").asText()) && "production_by_station".equals(ev.path("tool").asText())) {
                    assertTrue(ev.path("input").asText().contains("ST-002"), ev::toString);
                    assertTrue(ev.path("output").asText().contains("95.75"), ev::toString);
                    assertTrue(ev.path("durationMs").isNumber(), ev::toString);
                    hasDetailedTool = true;
                }
            }
            assertTrue(hasDetailedTool, () -> "Missing detailed tool trace: " + sqlRun.path("trace"));

            // 技能定义了查询却没有数据源、或绑定两个数据源，都在创建 Agent 时拒绝
            var noSource = call("POST", "agents", Map.of("name", "缺数据源", "instructions", "查产量",
                    "releaseId", "station-production-v1", "capabilityIds", List.of("preview_report")), 400);
            assertTrue(noSource.path("message").asText().contains("数据源"), noSource::toString);
            call("POST", "capabilities", Map.of("id", "another_db", "kind", "JDBC", "source", "demo",
                    "description", "第二个数据源", "operation", "datasource"), 201);
            var twoSources = call("POST", "agents", Map.of("name", "两个数据源", "instructions", "查产量",
                    "releaseId", "station-production-v1", "capabilityIds", List.of("production_db", "another_db")), 400);
            assertTrue(twoSources.path("message").asText().contains("最多绑定一个数据源"), twoSources::toString);

            // 修改与删除：智能体可改可删；被引用的能力不能删，解除引用后可以删
            var editedAgent = call("PUT", "agents/" + agent, Map.of("name", "验收（改）", "instructions", "生成报表并标注数据来源",
                    "releaseId", release, "capabilityIds", List.of("production_by_station", "preview_report")), 200);
            assertEquals("验收（改）", editedAgent.path("name").asText());
            assertEquals(agent, editedAgent.path("id").asText());
            assertEquals(2, editedAgent.path("capabilityIds").size());
            var editedTwoSources = call("PUT", "agents/" + agent, Map.of("name", "x", "instructions", "y",
                    "releaseId", "station-production-v1", "capabilityIds", List.of("production_db", "another_db")), 400);
            assertTrue(editedTwoSources.path("message").asText().contains("最多绑定一个数据源"), editedTwoSources::toString);
            var stillReferenced = call("DELETE", "capabilities/production_by_station", null, 400);
            assertTrue(stillReferenced.path("message").asText().contains("引用"), stillReferenced::toString);
            call("DELETE", "agents/" + agent, null, 204);
            call("DELETE", "agents/" + agent, null, 404);
            call("DELETE", "capabilities/external_read", null, 204);
            // 历史运行保存的是当时的配置快照，删除智能体后仍可读取
            assertEquals("SUCCEEDED", call("GET", "runs/" + published.path("id").asText(), null, 200).path("status").asText());

            // 存储拆分校验：快照表仅 1 行，事件表按 seq 追加，支持分页筛选且不返回 snapshot
            String publishedId = published.path("id").asText();
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(1) FROM run_snapshots WHERE run_id = ?", Integer.class, publishedId));
            assertTrue(jdbc.queryForObject("SELECT COUNT(1) FROM run_events WHERE run_id = ?", Integer.class, publishedId) >= 1);
            var filtered = call("GET", "runs?status=SUCCEEDED&limit=2", null, 200);
            assertEquals(2, filtered.size());
            assertTrue(filtered.get(0).path("spec").isMissingNode(), filtered::toString);
            assertTrue(call("GET", "runs?q=ST-002&limit=10", null, 200).size() >= 1);

            // 技能附带文件在线增改删 + 校验 + 草稿/版本删除与引用保护
            String yaml = """
                    queries:
                      by_station:
                        description: 按站号查产量
                        params:
                          station:
                            description: 站号
                    """;
            String goodSql = "SELECT station, production_tons FROM production WHERE station = :station";
            var withQueries = call("PUT", "skills/check-report", Map.of(
                    "markdown", edited,
                    "files", Map.of("queries/queries.yaml", yaml, "queries/by_station.sql", goodSql)), 200);
            assertTrue(withQueries.at("/pack/resources").has("queries/queries.yaml"), withQueries::toString);
            assertTrue(withQueries.at("/pack/resources").has("queries/by_station.sql"), withQueries::toString);
            var studioAfterEdit = call("GET", "studio", null, 200);
            boolean sawQueryCount = false;
            for (var d : studioAfterEdit.path("drafts")) {
                if ("check-report".equals(d.path("name").asText())) {
                    assertEquals(1, d.path("queries").asInt());
                    sawQueryCount = true;
                }
            }
            assertTrue(sawQueryCount);
            call("PUT", "skills/check-report", Map.of(
                    "markdown", edited,
                    "files", Map.of("queries/by_station.sql", "DELETE FROM production")), 400);
            var removedQueries = call("PUT", "skills/check-report", Map.of(
                    "markdown", edited,
                    "removeFiles", List.of("queries/queries.yaml", "queries/by_station.sql")), 200);
            assertTrue(removedQueries.at("/pack/resources").isEmpty(), removedQueries::toString);

            // 删除仍被智能体引用的发布版本须拒绝；删除草稿不影响已发布版本
            String tempAgent = call("POST", "agents", Map.of("name", "引用校验", "instructions", "生成报表",
                    "releaseId", release, "capabilityIds", List.of("production_by_station")), 201).path("id").asText();
            var blockedRelease = call("DELETE", "releases/" + release, null, 400);
            assertTrue(blockedRelease.path("message").asText().contains("引用"), blockedRelease::toString);
            call("DELETE", "skills/check-report", null, 204);
            call("GET", "skills/check-report", null, 404);
            assertEquals(release, call("GET", "releases/" + release, null, 200).path("id").asText());
            call("DELETE", "agents/" + tempAgent, null, 204);
            call("DELETE", "releases/" + release, null, 204);
            call("DELETE", "releases/" + release, null, 404);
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
        return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
    }
}
