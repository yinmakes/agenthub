package io.agenthub.runtime.api;

/** 单次运行的模型覆盖配置（仅在进程内存中传递，不持久化）。 */
public record ModelConfig(String mode, String modelName, String dashScopeKey,
                          String openAiBaseUrl, String openAiCompletionsPath, String openAiKey) {
    public static ModelConfig demo() {
        return new ModelConfig("DEMO", "DEMO", "", "", "", "");
    }
}
