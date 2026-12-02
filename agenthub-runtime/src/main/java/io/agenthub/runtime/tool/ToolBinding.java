package io.agenthub.runtime.tool;

import io.agentscope.core.tool.Toolkit;

@FunctionalInterface
public interface ToolBinding {
    void register(Toolkit toolkit);
}
