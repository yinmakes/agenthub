package io.agenthub.runtime.api;

import java.time.Instant;

/**
 * 单次运行轨迹中的一条事件，覆盖模型推理与工具调用。
 * 保持 {@code tool} 与 {@code status} 字段名以兼容早期持久化记录与调用方。
 */
public record RunEvent(String kind, String tool, String callId, String status,
                       String input, String output, boolean truncated,
                       Long durationMs, Integer inputTokens, Integer outputTokens, Integer totalTokens,
                       String createdAt) {

    public RunEvent(String tool, String status) {
        this("TOOL", tool, null, status, null, null, false, null, null, null, null, Instant.now().toString());
    }

    public static RunEvent tool(String name, String callId, String status,
                                String input, String output, boolean truncated, Long durationMs) {
        return new RunEvent("TOOL", name, callId, status, input, output, truncated,
                durationMs, null, null, null, Instant.now().toString());
    }

    public static RunEvent model(String modelName, String callId, String status,
                                 String output, boolean truncated, Long durationMs,
                                 Integer inputTokens, Integer outputTokens, Integer totalTokens) {
        return new RunEvent("MODEL", modelName, callId, status, null, output, truncated,
                durationMs, inputTokens, outputTokens, totalTokens, Instant.now().toString());
    }
}
