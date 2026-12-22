package io.agenthub.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.server.AgentHubApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

class DockerSandboxContractTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void rejectsEnablingSandboxWhenServerDisabled(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.sandbox.docker.enabled=false",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var studio = call(api, "GET", "studio", null, 200);
            assertFalse(studio.at("/sandbox/dockerEnabled").asBoolean());

            String releaseId = createSkillAndPublish(api, "py-disabled-skill");
            var err = call(api, "POST", "agents", Map.of(
                    "name", "沙箱测试",
                    "instructions", "运行脚本",
                    "releaseId", releaseId,
                    "capabilityIds", List.of(),
                    "sandboxEnabled", true), 400);
            assertTrue(err.path("message").asText().contains("Docker 容器沙箱"), err::toString);
        }
    }

    @Test
    void persistsAndTogglesSandboxWhenServerEnabledAndReadsLegacyAgents(@TempDir Path workspace) throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(AgentHubApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--agenthub.dashscope-key=", "--agenthub.model-base-url=",
                "--agenthub.workspace=" + workspace,
                "--agenthub.sandbox.docker.enabled=true",
                "--agenthub.sandbox.docker.image=python:3.12-slim",
                "--agenthub.sandbox.docker.network=none",
                "--agenthub.sandbox.docker.memory-mb=256",
                "--agenthub.sandbox.docker.cpus=2",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID())) {
            URI api = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/");
            var studio = call(api, "GET", "studio", null, 200);
            assertTrue(studio.at("/sandbox/dockerEnabled").asBoolean());
            assertEquals("python:3.12-slim", studio.at("/sandbox/image").asText());
            assertEquals("none", studio.at("/sandbox/network").asText());
            assertEquals(256, studio.at("/sandbox/memoryMb").asInt());
            assertEquals(2, studio.at("/sandbox/cpus").asLong());

            String releaseId = createSkillAndPublish(api, "py-enabled-skill");
            var created = call(api, "POST", "agents", Map.of(
                    "name", "Python 沙箱助手",
                    "instructions", "运行 scripts/main.py",
                    "releaseId", releaseId,
                    "capabilityIds", List.of(),
                    "sandboxEnabled", true), 201);
            String agentId = created.path("id").asText();
            assertTrue(created.path("sandboxEnabled").asBoolean());

            var updatedOff = call(api, "PUT", "agents/" + agentId, Map.of(
                    "name", "Python 沙箱助手",
                    "instructions", "运行 scripts/main.py",
                    "releaseId", releaseId,
                    "capabilityIds", List.of(),
                    "sandboxEnabled", false), 200);
            assertFalse(updatedOff.path("sandboxEnabled").asBoolean());

            var updatedKeep = call(api, "PUT", "agents/" + agentId, Map.of(
                    "name", "Python 沙箱助手",
                    "instructions", "运行 scripts/main.py",
                    "releaseId", releaseId,
                    "capabilityIds", List.of()), 200);
            assertFalse(updatedKeep.path("sandboxEnabled").asBoolean());

            // 兼容旧格式记录（缺少 sandboxEnabled 字段时反序列化为 false）
            var jdbc = context.getBean(JdbcTemplate.class);
            jdbc.update("INSERT INTO catalog(kind, id, payload, modified_at) VALUES (?, ?, ?, ?)",
                    "agent", "legacy-no-sandbox",
                    "{\"id\":\"legacy-no-sandbox\",\"name\":\"旧版智能体\",\"instructions\":\"回答问题\",\"releaseId\":\""
                            + releaseId + "\",\"capabilityIds\":[]}",
                    1L);
            var afterLegacy = call(api, "GET", "studio", null, 200);
            boolean foundLegacy = false;
            for (var item : afterLegacy.path("agents")) {
                if ("legacy-no-sandbox".equals(item.path("id").asText())) {
                    assertFalse(item.path("sandboxEnabled").asBoolean());
                    foundLegacy = true;
                }
            }
            assertTrue(foundLegacy);
        }
    }

    private String createSkillAndPublish(URI api, String name) throws Exception {
        String md = "---\nname: " + name + "\ndescription: 沙箱技能测试\n---\n执行脚本";
        call(api, "POST", "skills", Map.of("markdown", md), 201);
        return call(api, "POST", "skills/" + name + "/publish", null, 201).path("id").asText();
    }

    private JsonNode call(URI api, String method, String path, Object body, int expected) throws Exception {
        var builder = HttpRequest.newBuilder(api.resolve(path))
                .header("Content-Type", "application/json");
        if ("GET".equals(method)) {
            builder.GET();
        } else if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        }
        var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), () -> method + " " + path + " -> " + response.body());
        return response.body().isBlank() ? json.nullNode() : json.readTree(response.body());
    }
}
