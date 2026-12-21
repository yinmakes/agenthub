package io.agenthub.runtime.tool;

import io.agenthub.runtime.policy.RunPolicy;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 领域专家委派工具（Agent-as-a-Tool）。
 * 与 {@link ReadOnlyTool}（8 秒超时）不同，委派工具使用 {@link RunPolicy#DELEGATE_TIMEOUT}（120 秒），
 * 并运行在 {@code boundedElastic} 上，支持总控单轮并发委派多个专家子智能体。
 */
public final class DelegateTool {
    public static final String PREFIX = "delegate_";
    private static final int MAX_TASK_CHARS = 2000;
    private static final int MAX_CONTEXT_CHARS = 2000;

    private DelegateTool() {}

    public static ToolBinding binding(String name, String description, Invoker invoker) {
        return toolkit -> toolkit.registerAgentTool(new AgentTool() {
            @Override public String getName() { return name; }
            @Override public String getDescription() { return description; }
            @Override public boolean isReadOnly() { return true; }

            @Override
            public Map<String, Object> getParameters() {
                var properties = new LinkedHashMap<String, Object>();
                properties.put("task", Map.of(
                        "type", "string",
                        "description", "委派给该专家的具体子任务（1 至 2000 字符）"));
                properties.put("context", Map.of(
                        "type", "string",
                        "description", "可选。需要传递给该专家的背景信息或前置查询结果（不超过 2000 字符）"));
                return Map.of(
                        "type", "object",
                        "properties", properties,
                        "required", List.of("task"),
                        "additionalProperties", false);
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam call) {
                Map<String, Object> rawInput = call.getInput() == null ? Map.of() : call.getInput();
                Object taskObj = rawInput.get("task");
                if (!(taskObj instanceof String task) || task.isBlank() || task.length() > MAX_TASK_CHARS) {
                    return Mono.just(ToolResultBlock.error("委派参数 task 须为 1 至 " + MAX_TASK_CHARS + " 字符的字符串"));
                }
                Object ctxObj = rawInput.get("context");
                String context = "";
                if (ctxObj != null) {
                    if (!(ctxObj instanceof String ctxStr) || ctxStr.length() > MAX_CONTEXT_CHARS) {
                        return Mono.just(ToolResultBlock.error("委派参数 context 须为不超过 " + MAX_CONTEXT_CHARS + " 字符的字符串"));
                    }
                    context = ctxStr;
                }
                final String finalTask = task.strip();
                final String finalContext = context.strip();
                return Mono.fromCallable(() -> {
                            String output = invoker.invoke(finalTask, finalContext);
                            return ToolResultBlock.text(output == null ? "" : output).withState(ToolResultState.SUCCESS);
                        })
                        .subscribeOn(Schedulers.boundedElastic())
                        .timeout(RunPolicy.DELEGATE_TIMEOUT)
                        .onErrorResume(error -> Mono.just(ToolResultBlock.error(formatError(error))));
            }
        });
    }

    private static String formatError(Throwable error) {
        if (error instanceof TimeoutException) {
            return "委派专家执行超时（超过 " + RunPolicy.DELEGATE_TIMEOUT.toSeconds() + " 秒）";
        }
        Throwable cause = error;
        while (cause.getCause() != null && (cause.getMessage() == null || cause.getMessage().isBlank())) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        if (message == null || message.isBlank()) {
            return "委派专家执行失败：" + cause.getClass().getSimpleName();
        }
        message = message.replaceAll("\\s+", " ").strip();
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    @FunctionalInterface
    public interface Invoker {
        String invoke(String task, String context) throws Exception;
    }
}
