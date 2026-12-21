package io.agenthub.runtime.agentscope;

import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.runtime.tool.Parameter;
import io.agenthub.runtime.tool.ReadOnlyTool;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class HarnessTraceTest {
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
        var runtime = new HarnessRuntime(new AgentScopeModels("", "", "", "", "demo"));

        var result = runtime.execute(spec, List.of(tool), events::add);
        assertTrue(result.complete());
        assertNotNull(result.durationMs());
        assertTrue(result.durationMs() >= 0L);

        assertTrue(events.stream().anyMatch(e -> "MODEL".equals(e.kind())), () -> "Events: " + events);
        var toolEvent = events.stream()
                .filter(e -> "TOOL".equals(e.kind()) && "production_by_station".equals(e.tool()))
                .findFirst().orElseThrow(() -> new AssertionError("Missing tool event: " + events));
        assertNotNull(toolEvent.durationMs(), () -> "All events: " + events);
        assertTrue(toolEvent.input() != null && toolEvent.input().contains("ST-001"), toolEvent::toString);
        assertTrue(toolEvent.output() != null && toolEvent.output().contains("128.50"), toolEvent::toString);
        assertEquals("SUCCESS", toolEvent.status());
    }
}
