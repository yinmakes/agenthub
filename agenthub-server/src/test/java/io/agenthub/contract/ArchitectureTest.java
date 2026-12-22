package io.agenthub.contract;

import io.agenthub.runtime.api.RunSpec;
import io.agenthub.server.AgentHubApplication;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.spi.ToolProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ArchitectureTest {
    private static final String SERVER = "io.agenthub.server.";
    private static final String RUNTIME = "io.agenthub.runtime.";
    private static final Map<String, Set<String>> ALLOWED = Map.of(
            "agent", Set.of("skill", "plugin", "storage", "security"),
            "skill", Set.of("plugin", "storage", "security"),
            "execution", Set.of("agent", "skill", "plugin", "storage", "security"),
            "eval", Set.of("agent", "skill", "execution", "storage", "security"),
            "plugin", Set.of("credential", "storage", "security"),
            "security", Set.of(), "credential", Set.of(), "storage", Set.of());

    @Test
    void compiledDependenciesFollowModuleAndFeatureBoundaries() throws Exception {
        var tool = ToolProvider.findFirst("jdeps").orElseThrow();
        var report = new StringWriter();
        var writer = new PrintWriter(report);
        int code = tool.run(writer, writer, "--multi-release", "21", "-verbose:class", "-filter:none",
                location(RunSpec.class), location(AgentHubApplication.class));
        assertEquals(0, code, report::toString);
        var violations = new ArrayList<String>();
        var seen = new java.util.HashSet<String>();
        for (String line : report.toString().lines().toList()) {
            String[] fields = line.strip().split("\\s+");
            if (fields.length < 4 || !fields[1].equals("->")) continue;
            String from = fields[0], to = fields[2];
            if (!from.startsWith(RUNTIME) && !from.startsWith(SERVER)) continue;
            seen.add(from);
            if (forbidden(from, to)) violations.add(from + " -> " + to);
        }
        assertTrue(seen.contains(RunSpec.class.getName()) && seen.contains(AgentHubApplication.class.getName()),
                "检查必须覆盖 Runtime 和 Server 的编译产物");
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    private static boolean forbidden(String from, String to) {
        if (from.startsWith(RUNTIME)) {
            return to.startsWith(SERVER) || (from.startsWith(RUNTIME + "api.")
                    && (to.startsWith("io.agentscope.") || to.startsWith(RUNTIME + "agentscope.")
                    || to.startsWith(RUNTIME + "tool.") || to.startsWith("org.springframework.")));
        }
        if (to.startsWith("io.agentscope.")) return true;
        String owner = feature(from);
        if (owner.equals("config")) return false;
        if (to.startsWith(RUNTIME + "agentscope.")) return true;
        // 工具装配只发生在 plugin（能力层），其他业务包只拿工具名或经 ToolAssembler 间接使用。
        if (to.startsWith(RUNTIME + "tool.") && !from.startsWith(SERVER + "plugin.")) return true;
        if (!to.startsWith(SERVER)) return false;
        String dependency = feature(to);
        return !owner.equals(dependency) && !ALLOWED.getOrDefault(owner, Set.of()).contains(dependency);
    }

    private static String feature(String className) {
        return className.substring(SERVER.length()).split("\\.", 2)[0];
    }

    private static String location(Class<?> type) throws URISyntaxException {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }
}
