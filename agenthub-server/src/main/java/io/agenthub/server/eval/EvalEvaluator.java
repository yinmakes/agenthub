package io.agenthub.server.eval;

import io.agenthub.runtime.api.RunEvent;
import io.agenthub.server.execution.ExecutionService.Run;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 确定性回归断言引擎：零额外 LLM 成本，基于真实运行终态、Trace 工具调用、输出文本和耗时/Token 阈值判定通过与否。
 */
final class EvalEvaluator {
    record Evaluation(boolean passed, List<String> failures) {}

    private EvalEvaluator() {}

    static Evaluation evaluate(EvalService.Assertions assertions, Run run) {
        if (assertions == null) assertions = new EvalService.Assertions(List.of(), List.of(), List.of(), List.of(), true, null, null);
        var failures = new ArrayList<String>();
        boolean expectComplete = assertions.expectComplete() == null || assertions.expectComplete();
        if (expectComplete && !"SUCCEEDED".equals(run.status())) {
            failures.add("运行未成功，当前状态：" + run.status() + (run.error() == null ? "" : "（" + run.error() + "）"));
        }
        Set<String> calledTools = new LinkedHashSet<>();
        if (run.trace() != null) {
            for (RunEvent event : run.trace()) {
                if (event.kind() == null || "TOOL".equals(event.kind())) {
                    if (event.tool() != null) calledTools.add(event.tool());
                }
            }
        }
        if (assertions.mustCallTools() != null) {
            for (String tool : assertions.mustCallTools()) {
                if (tool != null && !tool.isBlank() && !calledTools.contains(tool.strip())) {
                    failures.add("未调用必需工具：" + tool.strip());
                }
            }
        }
        if (assertions.forbidTools() != null) {
            for (String tool : assertions.forbidTools()) {
                if (tool != null && !tool.isBlank() && calledTools.contains(tool.strip())) {
                    failures.add("调用了禁止工具：" + tool.strip());
                }
            }
        }
        String output = run.output() == null ? "" : run.output();
        if (assertions.outputContains() != null) {
            for (String expected : assertions.outputContains()) {
                if (expected != null && !expected.isBlank() && !output.contains(expected)) {
                    failures.add("输出未包含期望内容：" + expected);
                }
            }
        }
        if (assertions.outputNotContains() != null) {
            for (String forbidden : assertions.outputNotContains()) {
                if (forbidden != null && !forbidden.isBlank() && output.contains(forbidden)) {
                    failures.add("输出包含了禁止内容：" + forbidden);
                }
            }
        }
        if (assertions.maxDurationMs() != null && run.durationMs() != null && run.durationMs() > assertions.maxDurationMs()) {
            failures.add("耗时超限：" + run.durationMs() + " ms > " + assertions.maxDurationMs() + " ms");
        }
        if (assertions.maxTotalTokens() != null && run.totalTokens() != null && run.totalTokens() > assertions.maxTotalTokens()) {
            failures.add("Token 超限：" + run.totalTokens() + " > " + assertions.maxTotalTokens());
        }
        return new Evaluation(failures.isEmpty(), List.copyOf(failures));
    }
}
