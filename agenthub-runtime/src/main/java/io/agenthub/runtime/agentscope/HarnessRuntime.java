package io.agenthub.runtime.agentscope;

import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunResult;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.runtime.skill.SkillWorkspace;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.mcp.McpToolAdapter;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

public final class HarnessRuntime {
    private final AgentScopeModels models;

    public HarnessRuntime(AgentScopeModels models) {
        this.models = models;
    }

    public RunResult execute(RunSpec spec, List<ToolBinding> bindings, Consumer<RunEvent> onTool) throws IOException {
        var toolkit = new Toolkit();
        try {
            bindings.forEach(binding -> binding.register(toolkit));
            return execute(spec, toolkit, onTool);
        } finally {
            toolkit.closeMcpClients();
        }
    }

    private RunResult execute(RunSpec spec, Toolkit toolkit, Consumer<RunEvent> onTool) throws IOException {
        var repository = SkillWorkspace.prepare(spec.workspace(), spec.skill());
        var skillId = repository.getAllSkills().getFirst().getSkillId();
        Model model = models.forRun(skillId);
        var agent = HarnessAgent.builder().name("agenthub")
                .model(model).sysPrompt(spec.instructions()).workspace(spec.workspace()).skillRepository(repository)
                .toolkit(toolkit).maxIters(RunPolicy.MAX_ITERATIONS).maxRetries(1).stateStore(new InMemoryAgentStateStore())
                .permissionContext(permissions(toolkit))
                .disableShellTool().disableFilesystemTools().disableWebTools().disableToolsConfig()
                .disableSubagents().disableDynamicSubagents().disableAtPathExpansion()
                .disableDefaultWorkspaceSkills().disableMemoryTools().disableMemoryHooks()
                .disableTranscript()
                .build();
        var context = RuntimeContext.builder().sessionId(spec.sessionId()).build();
        try {
            var completed = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
            var failedTools = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
            var outcome = agent.streamEvents(user(spec.task()), context)
                    .doOnNext(event -> {
                        if (event instanceof ToolResultEndEvent tool) {
                            String name = tool.getToolCallName();
                            if (failed(tool.getState())) {
                                failedTools.add(name);
                            } else {
                                failedTools.remove(name);
                                completed.add(name);
                            }
                            String status = tool.getState() == ToolResultState.RUNNING ? "RETURNED" : tool.getState().name();
                            onTool.accept(new RunEvent(name, status));
                        }
                    })
                    .ofType(AgentResultEvent.class)
                    .map(event -> event.getResult().getTextContent())
                    .blockLast(RunPolicy.RUN_TIMEOUT);
            if (outcome == null || outcome.isBlank()) throw new IllegalStateException("Agent 未返回结果");
            if (model instanceof ReportDemoModel demo) {
                return new RunResult("DEMO", outcome, failedTools.isEmpty() && completed.containsAll(demo.availableSteps()));
            }
            return models.outcome(outcome, completed, failedTools);
        } finally {
            agent.close();
        }
    }

    private static Msg user(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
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
}
