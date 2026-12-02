package io.agenthub.runtime.agentscope;

import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentScopeModelsTest {
    @Test
    void realModelFailsOnlyWhenToolsFailed() {
        var models = new AgentScopeModels("", "http://127.0.0.1:1", "/v1/chat/completions", "key", "qwen-27b");
        assertTrue(models.outcome("输出", Set.of(), Set.of()).complete());
        assertTrue(models.outcome("输出", Set.of("production_by_station"), Set.of()).complete());
        assertFalse(models.outcome("输出", Set.of("load_skill_through_path"), Set.of("broken_read")).complete());
    }

    @Test
    void demoModelIsUsedWithoutAnyModelCredentials() {
        var models = new AgentScopeModels("", "", "", "", "qwen-27b");
        assertTrue(models.forRun("production-report") instanceof ReportDemoModel);
    }
}
