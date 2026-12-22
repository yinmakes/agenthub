package io.agenthub.runtime.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agenthub.runtime.api.DockerSandboxConfig;
import io.agenthub.runtime.api.ModelConfig;
import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.skill.SkillPack;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxClientOptions;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class DockerSandboxConfigTest {
    private static final SkillPack DEMO_SKILL = new SkillPack("""
            ---
            name: demo-py-skill
            description: Demo Python skill
            ---
            # Demo
            """, Map.of("scripts/main.py", "print('ok')\n".getBytes()));

    @Test
    void disabledUsesSafeDefaults() {
        var cfg = DockerSandboxConfig.disabled();
        assertFalse(cfg.enabled());
        assertEquals("python:3.12-slim", cfg.image());
        assertEquals("/workspace", cfg.workspaceRoot());
        assertEquals("none", cfg.network());
        assertEquals(512, cfg.memoryMb());
        assertEquals(1L, cfg.cpuCount());
        assertEquals(List.of("--pids-limit=128", "--security-opt=no-new-privileges"), cfg.additionalRunArgs());
    }

    @Test
    void enabledValidatesBoundaries() {
        assertThrows(IllegalArgumentException.class, () ->
                new DockerSandboxConfig(true, "bad image", "/workspace", "none", 512, 1L, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                new DockerSandboxConfig(true, "python:3.12-slim", "relative/dir", "none", 512, 1L, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                new DockerSandboxConfig(true, "python:3.12-slim", "/workspace/../etc", "none", 512, 1L, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                new DockerSandboxConfig(true, "python:3.12-slim", "/workspace", "bad net", 512, 1L, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                new DockerSandboxConfig(true, "python:3.12-slim", "/workspace", "none", 32, 1L, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                new DockerSandboxConfig(true, "python:3.12-slim", "/workspace", "none", 512, 0L, List.of()));
    }

    @Test
    void buildDockerFilesystemSpecMapsOptionsAndProjectionRoots() {
        var cfg = new DockerSandboxConfig(true, "python:3.12-slim", "/sandbox", "none", 256, 2L,
                List.of("--pids-limit=64", " ", "--security-opt=no-new-privileges"));
        var spec = HarnessRuntime.buildDockerFilesystemSpec(cfg);
        assertEquals(IsolationScope.SESSION, spec.getIsolationScope());

        var ctx = spec.toSandboxContext(Path.of("target/test-ws").toAbsolutePath());
        var options = (DockerSandboxClientOptions) ctx.getClientOptions();
        assertEquals("python:3.12-slim", options.getImage());
        assertEquals("/sandbox", options.getWorkspaceRoot());
        assertEquals("none", options.getNetwork());
        assertEquals(256L * 1024L * 1024L, options.getMemorySizeBytes());
        assertEquals(2L, options.getCpuCount());
        assertEquals(List.of("--pids-limit=64", "--security-opt=no-new-privileges"), options.getAdditionalRunArgs());

        var entry = ctx.getWorkspaceSpec().getEntries().get("__workspace_projection__");
        assertInstanceOf(WorkspaceProjectionEntry.class, entry);
        var projection = (WorkspaceProjectionEntry) entry;
        assertTrue(projection.getIncludeRoots().contains("published-skills"));
        assertTrue(projection.getIncludeRoots().contains(".skills-cache"));
    }

    @Test
    void effectiveInstructionsOnlyAppendsHintWhenSandboxEnabled() {
        assertEquals("base", HarnessRuntime.effectiveInstructions("base", DEMO_SKILL, null));
        assertEquals("base", HarnessRuntime.effectiveInstructions("base", DEMO_SKILL, DockerSandboxConfig.disabled()));

        var enabled = new DockerSandboxConfig(true, "python:3.12-slim", "/workspace", "none", 512, 1L, List.of());
        String result = HarnessRuntime.effectiveInstructions("base", DEMO_SKILL, enabled);
        assertTrue(result.startsWith("base"));
        assertTrue(result.contains("/workspace/published-skills/demo-py-skill"));
        assertTrue(result.contains("working_directory"));
    }

    @Test
    @EnabledIfSystemProperty(named = "agenthub.test.docker", matches = "true")
    void executesPythonScriptInsideRealDockerContainerAndCleansUp(@TempDir Path workspace) throws Exception {
        String script = """
                import json, os, sys
                a, b = int(sys.argv[1]), int(sys.argv[2])
                print(json.dumps({"product": a * b, "python": list(sys.version_info[:2]), "cwd": os.getcwd(), "platform": sys.platform}))
                """;
        var skill = new SkillPack("""
                ---
                name: demo-py-skill
                description: Real Docker Python execution test
                ---
                # Demo
                Run scripts/calc.py inside Docker sandbox.
                """, Map.of("scripts/calc.py", script.getBytes(StandardCharsets.UTF_8)));

        var jsonMapper = new ObjectMapper();
        var turn = new AtomicInteger(0);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                String bodyText = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String sse;
                if (turn.incrementAndGet() == 1) {
                    sse = """
                            data: {"id":"docker-t1","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call-py-1","type":"function","function":{"name":"execute","arguments":"{\\"command\\":\\"python3 /workspace/published-skills/demo-py-skill/scripts/calc.py 6 7\\"}"}}]},"finish_reason":"tool_calls"}]}

                            data: {"id":"docker-t1","choices":[],"usage":{"prompt_tokens":30,"completion_tokens":20,"total_tokens":50}}

                            data: [DONE]

                            """;
                } else {
                    JsonNode req = jsonMapper.readTree(bodyText);
                    String toolOut = "";
                    for (JsonNode msg : req.path("messages")) {
                        if ("tool".equals(msg.path("role").asText())) {
                            toolOut = msg.path("content").asText();
                        }
                    }
                    String raw = toolOut.startsWith("\"") && toolOut.endsWith("\"")
                            ? jsonMapper.readValue(toolOut, String.class)
                            : toolOut;
                    String reply = jsonMapper.writeValueAsString("SCRIPT_OUT: " + raw);
                    sse = "data: {\"id\":\"docker-t2\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":"
                            + reply + "},\"finish_reason\":\"stop\"}]}\n\n"
                            + "data: {\"id\":\"docker-t2\",\"choices\":[],\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":10,\"total_tokens\":50}}\n\n"
                            + "data: [DONE]\n\n";
                }
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            String image = System.getProperty("agenthub.test.docker.image", DockerSandboxConfig.DEFAULT_IMAGE);
            var sandboxCfg = new DockerSandboxConfig(true, image, "/workspace", "none", 512, 1L,
                    DockerSandboxConfig.DEFAULT_ADDITIONAL_RUN_ARGS);
            var modelCfg = new ModelConfig("OPENAI", "mock-docker", "",
                    "http://127.0.0.1:" + server.getAddress().getPort(), "/v1/chat/completions", "test-key");
            var spec = new RunSpec(workspace, "docker-e2e-session", "Test assistant", skill, "Run calc 6 * 7")
                    .withModel(modelCfg)
                    .withSandbox(sandboxCfg);
            var events = new ArrayList<RunEvent>();
            var runtime = new HarnessRuntime(new AgentScopeModels("", "", "", "", "demo"));

            var result = runtime.execute(spec, List.of(), events::add);
            assertTrue(result.complete(), () -> "Run incomplete: " + result + ", events=" + events);
            assertTrue(result.output().contains("\"product\": 42"), () -> "Output: " + result.output());

            var execEvent = events.stream()
                    .filter(e -> "TOOL".equals(e.kind()) && "execute".equals(e.tool()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing execute tool event: " + events));
            assertEquals("SUCCESS", execEvent.status(), execEvent::toString);
            assertNotNull(execEvent.output());
            String execOut = execEvent.output().startsWith("\"") && execEvent.output().endsWith("\"")
                    ? jsonMapper.readValue(execEvent.output(), String.class)
                    : execEvent.output();
            assertTrue(execOut.contains("\"product\": 42"), () -> execOut);
            assertTrue(execOut.contains("\"platform\": \"linux\""), () -> execOut);
            assertTrue(execOut.contains("\"cwd\": \"/workspace\""), () -> execOut);
            assertFalse(Files.exists(workspace), "Workspace should be cleaned up after execution");
        } finally {
            server.stop(0);
        }
    }
}
