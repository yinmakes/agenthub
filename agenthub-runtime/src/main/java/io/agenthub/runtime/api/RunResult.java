package io.agenthub.runtime.api;

public record RunResult(String model, String output, boolean complete,
                        Long durationMs, Integer inputTokens, Integer outputTokens, Integer totalTokens) {

    public RunResult(String model, String output, boolean complete) {
        this(model, output, complete, null, null, null, null);
    }

    public RunResult withMetrics(Long durationMs, Integer inputTokens, Integer outputTokens, Integer totalTokens) {
        return new RunResult(model, output, complete, durationMs, inputTokens, outputTokens, totalTokens);
    }
}
