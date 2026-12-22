package io.agenthub.server.config;

import io.agenthub.runtime.agentscope.AgentScopeModels;
import io.agenthub.runtime.agentscope.HarnessRuntime;
import io.agenthub.runtime.api.ModelConfig;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.agent.ModelProfileLookup;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.execution.RunExecutor;
import io.agenthub.server.plugin.CapabilityUsage;
import io.agenthub.server.plugin.ToolAssembler;
import io.agenthub.server.skill.SkillUsage;
import org.springframework.beans.factory.ObjectProvider;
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
    RunExecutor runExecutor(HarnessRuntime runtime, ToolAssembler tools, ModelSettingsService modelSettings) {
        return (spec, granted, builtinTools, modelProfileId, subAgents, subAgentInvoker, onEvent, onDelta) -> {
            ModelConfig resolved = modelSettings.resolveForRun(modelProfileId);
            return runtime.execute(resolved == null ? spec : spec.withModel(resolved),
                    tools.assemble(granted, spec.skill(), builtinTools, subAgents, subAgentInvoker), onEvent, onDelta);
        };
    }

    @Bean
    ThreadPoolTaskExecutor agentExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("agenthub-run-");
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(8);
        return executor;
    }
}
