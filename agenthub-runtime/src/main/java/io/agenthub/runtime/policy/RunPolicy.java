package io.agenthub.runtime.policy;

import java.time.Duration;
import java.util.List;

public final class RunPolicy {
    public static final int MAX_ITERATIONS = 7;
    public static final Duration RUN_TIMEOUT = Duration.ofSeconds(180);
    public static final Duration TOOL_TIMEOUT = Duration.ofSeconds(8);
    public static final Duration DELEGATE_TIMEOUT = Duration.ofSeconds(120);
    public static final int MAX_SUB_AGENTS = 8;
    public static final int MAX_DELEGATION_DEPTH = 2;
    public static final int MAX_DELEGATIONS_PER_RUN = 6;

    private RunPolicy() {}

    public static void validateCapabilities(List<String> ids) {
        if (ids == null || ids.size() > 8 || ids.stream().anyMatch(id -> id == null)
                || ids.stream().distinct().count() != ids.size()) {
            throw new IllegalArgumentException("每个 Agent 最多绑定 8 个不同能力");
        }
    }

    public static void validateSubAgents(List<String> ids) {
        if (ids == null) return;
        if (ids.size() > MAX_SUB_AGENTS || ids.stream().anyMatch(id -> id == null || id.isBlank())
                || ids.stream().distinct().count() != ids.size()) {
            throw new IllegalArgumentException("每个 Agent 最多委派 " + MAX_SUB_AGENTS + " 个不同子智能体");
        }
    }

    public static boolean allowsSource(boolean draftRun, String source) {
        return !draftRun || "demo".equals(source);
    }
}
