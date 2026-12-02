package io.agenthub.server.config;

import io.agenthub.runtime.agentscope.AgentScopeModels;
import io.agenthub.runtime.agentscope.HarnessRuntime;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.execution.RunExecutor;
import io.agenthub.server.plugin.ToolAssembler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
class RuntimeConfiguration {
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
    RunExecutor runExecutor(HarnessRuntime runtime, ToolAssembler tools) {
        return (spec, granted, onTool) -> runtime.execute(spec, tools.assemble(granted, spec.skill()), onTool);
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
