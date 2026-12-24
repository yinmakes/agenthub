package io.agenthub.server.config;

import io.agenthub.runtime.agentscope.AgentScopeModels;
import io.agenthub.runtime.agentscope.HarnessRuntime;
import io.agenthub.runtime.api.DockerSandboxConfig;
import io.agenthub.runtime.api.ModelConfig;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.agent.ModelProfileLookup;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.execution.RunExecutor;
import io.agenthub.server.plugin.CapabilityUsage;
import io.agenthub.server.plugin.ToolAssembler;
import io.agenthub.server.skill.SkillUsage;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
class RuntimeConfiguration {
    /**
     * 能力层删除能力前要确认没有智能体引用它；答案由智能体侧提供，能力层不直接依赖智能体包。
     * 智能体按需查找：能力层与智能体互相需要对方，构造期直接注入会形成循环依赖。
     */
    @Bean
    CapabilityUsage capabilityUsage(ObjectProvider<AgentService> agents) {
        return new CapabilityUsage() {
            @Override
            public java.util.List<String> agentsUsing(String capabilityId) {
                return agents.getObject().referencing(capabilityId);
            }

            @Override
            public java.util.List<String> otherOwnersAgentsUsing(String capabilityId, String ownerId) {
                return agents.getObject().referencingByOtherOwners(capabilityId, ownerId);
            }
        };
    }

    @Bean
    SkillUsage skillUsage(ObjectProvider<AgentService> agents) {
        return new SkillUsage() {
            @Override
            public java.util.List<String> agentsUsingRelease(String releaseId) {
                return agents.getObject().referencingRelease(releaseId);
            }

            @Override
            public java.util.List<String> otherOwnersAgentsUsingRelease(String releaseId, String ownerId) {
                return agents.getObject().referencingReleaseByOtherOwners(releaseId, ownerId);
            }
        };
    }

    @Bean
    ModelProfileLookup modelProfileLookup(ModelSettingsService modelSettings) {
        return modelSettings::existsProfile;
    }

    @Bean
    AgentScopeModels agentModels(RuntimeCredentials credentials) {
        return new AgentScopeModels(credentials.modelKey(), credentials.modelBaseUrl(),
                credentials.modelCompletionsPath(), credentials.modelApiKey(), credentials.modelName());
    }

    @Bean
    HarnessRuntime harnessRuntime(AgentScopeModels models) {
        return new HarnessRuntime(models);
    }

    @Bean
    DockerSandboxConfig dockerSandboxConfig(
            @Value("${agenthub.sandbox.docker.enabled:false}") boolean enabled,
            @Value("${agenthub.sandbox.docker.image:python:3.12-slim}") String image,
            @Value("${agenthub.sandbox.docker.workspace-root:/workspace}") String workspaceRoot,
            @Value("${agenthub.sandbox.docker.network:none}") String network,
            @Value("${agenthub.sandbox.docker.memory-mb:512}") int memoryMb,
            @Value("${agenthub.sandbox.docker.cpus:1}") long cpus,
            @Value("${agenthub.sandbox.docker.additional-run-args:--pids-limit=128,--security-opt=no-new-privileges}") String additionalRunArgs) {
        List<String> args = Arrays.stream(additionalRunArgs.split(","))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
        return new DockerSandboxConfig(enabled, image, workspaceRoot, network, memoryMb, cpus, args);
    }

    @Bean
    RunExecutor runExecutor(HarnessRuntime runtime, ToolAssembler tools, ModelSettingsService modelSettings,
                            DockerSandboxConfig dockerSandbox) {
        return (spec, granted, builtinTools, modelProfileId, sandboxEnabled, subAgents, subAgentInvoker, onEvent, onDelta) -> {
            ModelConfig resolved = modelSettings.resolveForRun(modelProfileId);
            RunSpec effective = resolved == null ? spec : spec.withModel(resolved);
            if (sandboxEnabled && dockerSandbox.enabled()) {
                effective = effective.withSandbox(dockerSandbox);
            }
            return runtime.execute(effective,
                    tools.assemble(granted, effective.skill(), builtinTools, subAgents, subAgentInvoker), onEvent, onDelta);
        };
    }

    @Bean
    ThreadPoolTaskExecutor agentExecutor(
            @Value("${agenthub.execution.core-pool-size:2}") int corePoolSize,
            @Value("${agenthub.execution.max-pool-size:2}") int maxPoolSize,
            @Value("${agenthub.execution.queue-capacity:8}") int queueCapacity) {
        int core = Math.max(1, corePoolSize);
        int max = Math.max(core, maxPoolSize);
        int queue = Math.max(1, queueCapacity);
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("agenthub-run-");
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        return executor;
    }
}
