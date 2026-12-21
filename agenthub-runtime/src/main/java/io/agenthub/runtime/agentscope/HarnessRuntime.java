package io.agenthub.runtime.agentscope;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.runtime.api.ConversationTurn;
import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunResult;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.runtime.skill.SkillWorkspace;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.mcp.McpToolAdapter;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.hook.PreActingEvent;
import io.agentscope.core.hook.PreReasoningEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import reactor.core.publisher.Mono;

public final class HarnessRuntime {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AgentScopeModels models;

    public HarnessRuntime(AgentScopeModels models) {
        this.models = models;
    }

    public RunResult execute(RunSpec spec, List<ToolBinding> bindings, Consumer<RunEvent> onEvent) throws IOException {
        return execute(spec, bindings, onEvent, null);
    }

    public RunResult execute(RunSpec spec, List<ToolBinding> bindings, Consumer<RunEvent> onEvent,
                             BiConsumer<String, String> onDelta) throws IOException {
        var toolkit = new Toolkit();
        try {
            bindings.forEach(binding -> binding.register(toolkit));
            return execute(spec, toolkit, onEvent, onDelta);
        } finally {
            toolkit.closeMcpClients();
        }
    }

    private RunResult execute(RunSpec spec, Toolkit toolkit, Consumer<RunEvent> onEvent,
                              BiConsumer<String, String> onDelta) throws IOException {
        long runStartNanos = System.nanoTime();
        var repository = SkillWorkspace.prepare(spec.workspace(), spec.skill());
        var skillId = repository.getAllSkills().getFirst().getSkillId();
        Model model = models.forRun(skillId, spec.model());
        var recorder = new TraceRecorder(onEvent);
        var agent = HarnessAgent.builder().name("agenthub")
                .model(model).sysPrompt(spec.instructions()).workspace(spec.workspace()).skillRepository(repository)
                .toolkit(toolkit).maxIters(RunPolicy.MAX_ITERATIONS).maxRetries(1).stateStore(new InMemoryAgentStateStore())
                .permissionContext(permissions(toolkit))
                .hook(recorder)
                .disableShellTool().disableFilesystemTools().disableWebTools().disableToolsConfig()
                .disableSubagents().disableDynamicSubagents().disableAtPathExpansion()
                .disableDefaultWorkspaceSkills().disableMemoryTools().disableMemoryHooks()
                .disableTranscript()
                .build();
        var context = RuntimeContext.builder().sessionId(spec.sessionId()).build();
        try {
            var completed = ConcurrentHashMap.<String>newKeySet();
            var failedTools = ConcurrentHashMap.<String>newKeySet();
            var seenFallback = new ConcurrentHashMap<String, RunEvent>();
            var outcome = agent.streamEvents(buildInputMessages(spec), context)
                    .doOnNext(event -> {
                        if (event instanceof ToolResultEndEvent tool) {
                            String name = tool.getToolCallName();
                            if (failed(tool.getState())) {
                                failedTools.add(name);
                            } else {
                                failedTools.remove(name);
                                completed.add(name);
                            }
                            if (tool.getToolCallId() != null) {
                                seenFallback.put(tool.getToolCallId(),
                                        new RunEvent(name, normalizeState(tool.getState())));
                            }
                        } else if (event instanceof TextBlockDeltaEvent delta && onDelta != null) {
                            String text = delta.getDelta();
                            if (text != null && !text.isEmpty()) {
                                onDelta.accept(delta.getReplyId(), text);
                            }
                        }
                    })
                    .ofType(AgentResultEvent.class)
                    .map(event -> event.getResult().getTextContent())
                    .blockLast(RunPolicy.RUN_TIMEOUT);
            // 极少数未进入 PostActingEvent 的工具结果（如 SDK 直接拒绝），在结束时补记。
            seenFallback.forEach((callId, fallback) -> {
                if (!recorder.recorded(callId)) {
                    onEvent.accept(fallback);
                }
            });
            if (outcome == null || outcome.isBlank()) throw new IllegalStateException("Agent 未返回结果");
            long durationMs = elapsedMs(runStartNanos);
            RunResult result = model instanceof ReportDemoModel demo
                    ? new RunResult("DEMO", outcome, failedTools.isEmpty() && completed.containsAll(demo.availableSteps()))
                    : models.outcome(spec.model() != null ? spec.model().modelName() : null, outcome, completed, failedTools);
            return result.withMetrics(durationMs, recorder.inputTokens(), recorder.outputTokens(), recorder.totalTokens());
        } finally {
            agent.close();
            try {
                SkillWorkspace.cleanup(spec.workspace());
            } catch (IOException ignored) {
                // 单次运行临时目录清理失败不影响主流程结果。
            }
        }
    }

    private static List<Msg> buildInputMessages(RunSpec spec) {
        var history = spec.history();
        if (history == null || history.isEmpty()) {
            return List.of(user(spec.task()));
        }
        var messages = new ArrayList<Msg>(history.size() + 1);
        for (ConversationTurn turn : history) {
            MsgRole role = "assistant".equals(turn.role()) ? MsgRole.ASSISTANT : MsgRole.USER;
            messages.add(Msg.builder().role(role).textContent(turn.content()).build());
        }
        messages.add(user(spec.task()));
        return messages;
    }

    private static Msg user(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static String normalizeState(ToolResultState state) {
        if (state == null) return "UNKNOWN";
        return state == ToolResultState.RUNNING ? "RETURNED" : state.name();
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    static boolean failed(ToolResultState state) {
        return switch (state) {
            case SUCCESS, RUNNING -> false;
            default -> true;
        };
    }

    /**
     * MCP 工具在 SDK 里按"需要审批"处理，无人值守的运行会停在审批上、工具不执行。
     * 这里登记的 MCP 工具都来自用户显式授权的能力，按工具名放行；其他工具的判定不变。
     */
    static PermissionContextState permissions(Toolkit toolkit) {
        var builder = PermissionContextState.builder();
        for (String name : toolkit.getToolNames()) {
            if (name.startsWith(McpToolAdapter.MCP_PREFIX)) {
                builder.addAllowRule(name, new PermissionRule(name, "", PermissionBehavior.ALLOW, "agenthub"));
            }
        }
        return builder.build();
    }

    private static final class TraceRecorder implements Hook {
        private final Consumer<RunEvent> sink;
        private final AtomicLong modelStart = new AtomicLong(0L);
        private final ConcurrentHashMap<String, Long> toolStarts = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, String> toolInputs = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Boolean> emittedTools = new ConcurrentHashMap<>();
        private final AtomicBoolean hasUsage = new AtomicBoolean(false);
        private final AtomicInteger inputSum = new AtomicInteger(0);
        private final AtomicInteger outputSum = new AtomicInteger(0);
        private final AtomicInteger totalSum = new AtomicInteger(0);

        private TraceRecorder(Consumer<RunEvent> sink) {
            this.sink = sink;
        }

        boolean recorded(String callId) {
            return callId != null && emittedTools.containsKey(callId);
        }

        Integer inputTokens() {
            return hasUsage.get() ? inputSum.get() : null;
        }

        Integer outputTokens() {
            return hasUsage.get() ? outputSum.get() : null;
        }

        Integer totalTokens() {
            return hasUsage.get() ? totalSum.get() : null;
        }

        @Override
        public <T extends HookEvent> Mono<T> onEvent(T event) {
            if (event instanceof PreReasoningEvent) {
                modelStart.set(System.nanoTime());
            } else if (event instanceof PostReasoningEvent post) {
                recordModel(post);
            } else if (event instanceof PreActingEvent pre) {
                recordToolStart(pre);
            } else if (event instanceof PostActingEvent post) {
                recordToolEnd(post);
            }
            return Mono.just(event);
        }

        private void recordModel(PostReasoningEvent event) {
            long start = modelStart.getAndSet(0L);
            Long durationMs = start > 0L ? elapsedMs(start) : null;
            Msg message = event.getReasoningMessage();
            ChatUsage usage = message == null ? null : message.getChatUsage();
            Integer inTok = null;
            Integer outTok = null;
            Integer totalTok = null;
            if (usage != null) {
                inTok = usage.getInputTokens();
                outTok = usage.getOutputTokens();
                totalTok = usage.getTotalTokens();
                hasUsage.set(true);
                inputSum.addAndGet(inTok);
                outputSum.addAndGet(outTok);
                totalSum.addAndGet(totalTok);
                if (durationMs == null && usage.getTime() > 0) {
                    durationMs = Math.round(usage.getTime() * 1000.0);
                }
            }
            String summary = summarizeReasoning(message);
            var safe = TraceSanitizer.sanitize(summary, TraceSanitizer.MAX_OUTPUT_BYTES);
            String modelName = event.getModelName() == null || event.getModelName().isBlank() ? "model" : event.getModelName();
            String callId = message == null ? null : message.getId();
            sink.accept(RunEvent.model(modelName, callId, "SUCCESS", safe.value(), safe.truncated(),
                    durationMs, inTok, outTok, totalTok));
        }

        private void recordToolStart(PreActingEvent event) {
            ToolUseBlock use = event.getToolUse();
            if (use == null || use.getId() == null) return;
            toolStarts.put(use.getId(), System.nanoTime());
            toolInputs.put(use.getId(), toJson(use.getInput()));
        }

        private void recordToolEnd(PostActingEvent event) {
            ToolUseBlock use = event.getToolUse();
            ToolResultBlock result = event.getToolResult();
            String callId = use != null && use.getId() != null ? use.getId() : (result == null ? null : result.getId());
            String name = use != null && use.getName() != null ? use.getName() : (result == null ? "tool" : result.getName());
            Long start = callId == null ? null : toolStarts.remove(callId);
            Long durationMs = start == null ? null : elapsedMs(start);
            String rawInput = callId == null ? null : toolInputs.remove(callId);
            if (rawInput == null && use != null) rawInput = toJson(use.getInput());
            String rawOutput = result == null ? "" : formatBlocks(result.getOutput());
            var safeIn = TraceSanitizer.sanitize(rawInput, TraceSanitizer.MAX_INPUT_BYTES);
            var safeOut = TraceSanitizer.sanitize(rawOutput, TraceSanitizer.MAX_OUTPUT_BYTES);
            boolean truncated = safeIn.truncated() || safeOut.truncated();
            String status = result == null ? "UNKNOWN" : normalizeState(result.getState());
            if (callId != null) emittedTools.put(callId, Boolean.TRUE);
            sink.accept(RunEvent.tool(name, callId, status, safeIn.value(), safeOut.value(), truncated, durationMs));
        }

        private static String summarizeReasoning(Msg message) {
            if (message == null || message.getContent() == null) return "";
            List<ContentBlock> blocks = message.getContent();
            List<ToolUseBlock> toolCalls = blocks.stream().filter(ToolUseBlock.class::isInstance)
                    .map(ToolUseBlock.class::cast).toList();
            String text = formatBlocks(blocks);
            if (toolCalls.isEmpty()) return text;
            String calls = toolCalls.stream()
                    .map(call -> call.getName() + "(" + toJson(call.getInput()) + ")")
                    .collect(Collectors.joining("\n"));
            return text.isBlank() ? "调用工具：\n" + calls : text + "\n\n调用工具：\n" + calls;
        }

        private static String formatBlocks(List<ContentBlock> blocks) {
            if (blocks == null || blocks.isEmpty()) return "";
            return blocks.stream()
                    .filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast)
                    .map(TextBlock::getText)
                    .collect(Collectors.joining("\n"));
        }

        private static String toJson(Map<String, Object> input) {
            if (input == null || input.isEmpty()) return "{}";
            try {
                return JSON.writeValueAsString(input);
            } catch (Exception e) {
                return String.valueOf(input);
            }
        }
    }
}
