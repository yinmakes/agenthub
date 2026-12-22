package io.agenthub.runtime.agentscope;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.runtime.api.ConversationTurn;
import io.agenthub.runtime.api.DockerSandboxConfig;
import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunResult;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.runtime.skill.SkillWorkspace;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.mcp.McpToolAdapter;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerFilesystemSpec;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;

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
        boolean sandboxEnabled = spec.sandbox() != null && spec.sandbox().enabled();
        Model model = models.forRun(skillId, spec.model());
        var recorder = new TraceRecorder(onEvent);
        var builder = HarnessAgent.builder().name("agenthub")
                .model(model).sysPrompt(effectiveInstructions(spec.instructions(), spec.skill(), spec.sandbox()))
                .workspace(spec.workspace()).skillRepository(repository)
                .toolkit(toolkit).maxIters(RunPolicy.MAX_ITERATIONS).maxRetries(1).stateStore(new InMemoryAgentStateStore())
                .permissionContext(permissions(toolkit, sandboxEnabled))
                .middleware(recorder)
                .disableFilesystemTools().disableWebTools().disableToolsConfig()
                .disableSubagents().disableDynamicSubagents().disableAtPathExpansion()
                .disableDefaultWorkspaceSkills().disableMemoryTools().disableMemoryHooks()
                .disableTranscript();
        if (sandboxEnabled) {
            builder.filesystem(buildDockerFilesystemSpec(spec.sandbox()));
        } else {
            builder.disableShellTool();
        }
        var agent = builder.build();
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
            // 极少数未进入 onActing 的工具结果（如参数畸形或 SDK 直接拒绝），在结束时补记。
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

    static DockerFilesystemSpec buildDockerFilesystemSpec(DockerSandboxConfig config) {
        var spec = new DockerFilesystemSpec()
                .image(config.image())
                .workspaceRoot(config.workspaceRoot())
                .network(config.network())
                .memorySizeBytes(config.memoryMb() * 1024L * 1024L)
                .cpuCount(config.cpuCount());
        if (!config.additionalRunArgs().isEmpty()) {
            spec.additionalRunArgs(config.additionalRunArgs());
        }
        spec.isolationScope(IsolationScope.SESSION)
                .workspaceProjectionEnabled(true)
                .workspaceProjectionRoots(List.of(
                        "AGENTS.md", "skills", "subagents", "knowledge", ".skills-cache", "published-skills"));
        return spec;
    }

    static String effectiveInstructions(String instructions, SkillPack skill, DockerSandboxConfig sandbox) {
        if (sandbox == null || !sandbox.enabled()) {
            return instructions;
        }
        String root = sandbox.workspaceRoot().endsWith("/")
                ? sandbox.workspaceRoot().substring(0, sandbox.workspaceRoot().length() - 1)
                : sandbox.workspaceRoot();
        String skillDir = root + "/published-skills/" + skill.name();
        String note = """

                ## Docker 沙箱执行环境
                当前运行已启用隔离的 Docker 容器沙箱（网络策略：%s，工作目录：`%s`）。
                当前技能包已投影到容器路径：`%s`。
                如需执行技能包内的 Python 或 Shell 脚本，请调用 `execute` 工具直接运行绝对路径命令（例如：`python3 %s/scripts/xxx.py`），**不要传入 `working_directory` 参数**。
                """.formatted(sandbox.network(), root, skillDir, skillDir);
        return (instructions == null ? "" : instructions) + note;
    }

    /**
     * MCP 工具在 SDK 里按"需要审批"处理，无人值守的运行会停在审批上、工具不执行。
     * 这里登记的 MCP 工具都来自用户显式授权的能力，按工具名放行；启用 Docker 沙箱时额外放行沙箱内 `execute` 工具。
     */
    static PermissionContextState permissions(Toolkit toolkit) {
        return permissions(toolkit, false);
    }

    static PermissionContextState permissions(Toolkit toolkit, boolean sandboxEnabled) {
        var builder = PermissionContextState.builder();
        for (String name : toolkit.getToolNames()) {
            if (name.startsWith(McpToolAdapter.MCP_PREFIX)) {
                builder.addAllowRule(name, new PermissionRule(name, "", PermissionBehavior.ALLOW, "agenthub"));
            }
        }
        if (sandboxEnabled) {
            builder.addAllowRule(ShellExecuteTool.NAME,
                    new PermissionRule(ShellExecuteTool.NAME, "", PermissionBehavior.ALLOW, "agenthub"));
        }
        return builder.build();
    }

    private static final class TraceRecorder implements MiddlewareBase {
        private final Consumer<RunEvent> sink;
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
        public Flux<AgentEvent> onModelCall(
                Agent agent,
                RuntimeContext ctx,
                ModelCallInput input,
                Function<ModelCallInput, Flux<AgentEvent>> next) {
            return Flux.defer(() -> {
                long startNanos = System.nanoTime();
                String rawModelName = input.model() == null ? null : input.model().getModelName();
                String modelName = rawModelName == null || rawModelName.isBlank() ? "model" : rawModelName;
                var textBuf = new StringBuilder();
                var toolCalls = new LinkedHashMap<String, ToolCallRecord>();
                var replyId = new AtomicReference<String>();
                var usageRef = new AtomicReference<ChatUsage>();
                var recorded = new AtomicBoolean(false);

                return next.apply(input)
                        .doOnNext(event -> {
                            if (event instanceof ModelCallStartEvent start) {
                                if (start.getReplyId() != null) replyId.set(start.getReplyId());
                            } else if (event instanceof TextBlockDeltaEvent delta) {
                                if (delta.getReplyId() != null) replyId.compareAndSet(null, delta.getReplyId());
                                if (delta.getDelta() != null) textBuf.append(delta.getDelta());
                            } else if (event instanceof ToolCallStartEvent callStart) {
                                if (callStart.getReplyId() != null) replyId.compareAndSet(null, callStart.getReplyId());
                                String key = callStart.getToolCallId() != null
                                        ? callStart.getToolCallId()
                                        : "tool-" + toolCalls.size();
                                String name = callStart.getToolCallName() != null ? callStart.getToolCallName() : "tool";
                                toolCalls.putIfAbsent(key, new ToolCallRecord(name));
                            } else if (event instanceof ToolCallDeltaEvent callDelta) {
                                if (callDelta.getToolCallId() != null && callDelta.getDelta() != null) {
                                    String name = callDelta.getToolCallName() != null ? callDelta.getToolCallName() : "tool";
                                    toolCalls.computeIfAbsent(callDelta.getToolCallId(), k -> new ToolCallRecord(name))
                                            .args.append(callDelta.getDelta());
                                }
                            } else if (event instanceof ModelCallEndEvent end) {
                                if (end.getReplyId() != null) replyId.compareAndSet(null, end.getReplyId());
                                if (end.getUsage() != null) usageRef.set(end.getUsage());
                                if (recorded.compareAndSet(false, true)) {
                                    recordModel(modelName, replyId.get(), startNanos, usageRef.get(),
                                            textBuf.toString(), toolCalls);
                                }
                            }
                        })
                        .doOnComplete(() -> {
                            if (recorded.compareAndSet(false, true)) {
                                recordModel(modelName, replyId.get(), startNanos, usageRef.get(),
                                        textBuf.toString(), toolCalls);
                            }
                        });
            });
        }

        @Override
        public Flux<AgentEvent> onActing(
                Agent agent,
                RuntimeContext ctx,
                ActingInput input,
                Function<ActingInput, Flux<AgentEvent>> next) {
            return Flux.defer(() -> {
                long batchStartNanos = System.nanoTime();
                var toolStarts = new ConcurrentHashMap<String, Long>();
                var toolInputs = new ConcurrentHashMap<String, String>();
                var toolNames = new ConcurrentHashMap<String, String>();
                var toolOutputs = new ConcurrentHashMap<String, StringBuilder>();

                if (input.toolCalls() != null) {
                    for (ToolUseBlock use : input.toolCalls()) {
                        if (use == null || use.getId() == null) continue;
                        String id = use.getId();
                        toolStarts.put(id, batchStartNanos);
                        toolInputs.put(id, toJson(use.getInput()));
                        toolNames.put(id, use.getName() != null ? use.getName() : "tool");
                    }
                }

                return next.apply(input).doOnNext(event -> {
                    if (event instanceof ToolResultStartEvent start) {
                        String id = start.getToolCallId();
                        if (id != null) {
                            toolStarts.put(id, System.nanoTime());
                            if (start.getToolCallName() != null) {
                                toolNames.putIfAbsent(id, start.getToolCallName());
                            }
                            toolOutputs.computeIfAbsent(id, k -> new StringBuilder());
                        }
                    } else if (event instanceof ToolResultTextDeltaEvent delta) {
                        String id = delta.getToolCallId();
                        if (id != null && delta.getDelta() != null) {
                            toolOutputs.computeIfAbsent(id, k -> new StringBuilder()).append(delta.getDelta());
                        }
                    } else if (event instanceof ToolResultEndEvent end) {
                        String callId = end.getToolCallId();
                        String fallbackName = callId == null ? "tool" : toolNames.remove(callId);
                        if (fallbackName == null) fallbackName = "tool";
                        String name = end.getToolCallName() != null ? end.getToolCallName() : fallbackName;
                        Long start = callId == null ? null : toolStarts.remove(callId);
                        Long durationMs = start == null ? null : elapsedMs(start);
                        String rawInput = callId == null ? null : toolInputs.remove(callId);
                        StringBuilder outBuf = callId == null ? null : toolOutputs.remove(callId);
                        String rawOutput = outBuf == null ? "" : outBuf.toString();
                        var safeIn = TraceSanitizer.sanitize(rawInput, TraceSanitizer.MAX_INPUT_BYTES);
                        var safeOut = TraceSanitizer.sanitize(rawOutput, TraceSanitizer.MAX_OUTPUT_BYTES);
                        boolean truncated = safeIn.truncated() || safeOut.truncated();
                        String status = normalizeState(end.getState());
                        if (callId != null) emittedTools.put(callId, Boolean.TRUE);
                        sink.accept(RunEvent.tool(name, callId, status, safeIn.value(), safeOut.value(),
                                truncated, durationMs));
                    }
                });
            });
        }

        private void recordModel(String modelName, String callId, long startNanos, ChatUsage usage,
                                 String text, LinkedHashMap<String, ToolCallRecord> toolCalls) {
            Long durationMs = elapsedMs(startNanos);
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
            }
            String summary = summarizeReasoning(text, toolCalls);
            var safe = TraceSanitizer.sanitize(summary, TraceSanitizer.MAX_OUTPUT_BYTES);
            sink.accept(RunEvent.model(modelName, callId, "SUCCESS", safe.value(), safe.truncated(),
                    durationMs, inTok, outTok, totalTok));
        }

        private static String summarizeReasoning(String text, LinkedHashMap<String, ToolCallRecord> toolCalls) {
            if (toolCalls.isEmpty()) return text;
            String calls = toolCalls.values().stream()
                    .map(rec -> rec.args.isEmpty() ? rec.name : rec.name + "(" + rec.args + ")")
                    .collect(Collectors.joining("\n"));
            return text.isBlank() ? "调用工具：\n" + calls : text + "\n\n调用工具：\n" + calls;
        }

        private static String toJson(Map<String, Object> input) {
            if (input == null || input.isEmpty()) return "{}";
            try {
                return JSON.writeValueAsString(input);
            } catch (Exception e) {
                return String.valueOf(input);
            }
        }

        private static final class ToolCallRecord {
            final String name;
            final StringBuilder args = new StringBuilder();

            ToolCallRecord(String name) {
                this.name = name;
            }
        }
    }
}
