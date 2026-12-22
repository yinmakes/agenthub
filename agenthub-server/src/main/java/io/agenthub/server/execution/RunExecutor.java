package io.agenthub.server.execution;

import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunResult;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.ToolAssembler.SubAgentInvoker;
import io.agenthub.server.plugin.ToolAssembler.SubAgentSpec;
import java.io.IOException;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

@FunctionalInterface
public interface RunExecutor {
    RunResult execute(RunSpec spec, List<Capability> grantedTools, List<String> builtinTools,
                      String modelProfileId, boolean sandboxEnabled,
                      List<SubAgentSpec> subAgents, SubAgentInvoker subAgentInvoker,
                      Consumer<RunEvent> onEvent, BiConsumer<String, String> onDelta) throws IOException;
}
