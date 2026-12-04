package io.agenthub.server.config;

import io.agenthub.runtime.agentscope.AgentScopeModels;
import io.agenthub.server.credential.RuntimeCredentials;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 模型运行时切换：在部署配置（{@link RuntimeCredentials}）之上叠加一份进程内存中的覆盖值。
 * 覆盖值只保存凭据引用名，真实密钥仍由部署环境注入并在绑定时解析；重启后覆盖失效，回到部署配置。
 */
@Service
public class ModelSettingsService {
    private static final Set<String> MODES = Set.of("DEMO", "DASHSCOPE", "OPENAI");

    /** 页面提交的设置：mode 为运行模式，引用名为部署配置中的属性名或环境变量名。 */
    public record Settings(String mode, String modelName, String dashScopeKeyRef, String baseUrl,
                           String completionsPath, String openAiKeyRef) {}

    /** 页面读取的状态：当前生效配置、是否处于运行时覆盖，以及部署配置里 Key 的可用性（不含任何真实密钥）。 */
    public record Status(String mode, String modelName, boolean overridden, Settings override,
                         boolean dashScopeKeyConfigured, boolean openAiKeyConfigured, Deployed deployed) {}

    /** 部署配置的固定值：地址与路径不是密钥，可以回显；Key 只暴露是否已配置。 */
    public record Deployed(String mode, String modelName, String baseUrl, String completionsPath,
                           String dashScopeKeyRef, String openAiKeyRef) {}

    private final RuntimeCredentials credentials;
    private final AgentScopeModels models;
    private volatile Settings override;

    ModelSettingsService(RuntimeCredentials credentials, AgentScopeModels models) {
        this.credentials = credentials;
        this.models = models;
    }

    /** 应用一次运行时切换：立即校验并解析引用，失败则保持原配置不变。 */
    public synchronized Settings apply(Settings next) {
        if (next == null || next.mode() == null || !MODES.contains(next.mode())) {
            throw new IllegalArgumentException("请选择运行模式：离线演示、DashScope 或 OpenAI 兼容");
        }
        String modelName = blankToEmpty(next.modelName()).strip();
        switch (next.mode()) {
            case "DEMO" -> models.update("", "", "", "", modelName.isBlank() ? credentials.modelName() : modelName);
            case "DASHSCOPE" -> {
                if (modelName.isBlank()) throw new IllegalArgumentException("请填写模型名称");
                String key = resolveKey(next.dashScopeKeyRef(), credentials.modelKey(),
                        "DashScope Key", "DASHSCOPE_API_KEY");
                models.update(key, "", "", "", modelName);
            }
            case "OPENAI" -> {
                if (modelName.isBlank()) throw new IllegalArgumentException("请填写模型名称");
                String baseUrl = blankToEmpty(next.baseUrl()).strip();
                if (!baseUrl.matches("https?://\\S+")) throw new IllegalArgumentException("OpenAI Base URL 须以 http(s):// 开头");
                String path = blankToEmpty(next.completionsPath()).strip();
                if (path.isBlank()) path = credentials.modelCompletionsPath();
                if (path.isBlank() || !path.startsWith("/")) throw new IllegalArgumentException("接口路径须以 / 开头，如 /v1/chat/completions");
                String key = resolveKey(next.openAiKeyRef(), credentials.modelApiKey(), "OpenAI Key", "AGENTHUB_MODEL_API_KEY");
                models.update("", baseUrl, path, key, modelName);
            }
            default -> throw new IllegalArgumentException("请选择运行模式：离线演示、DashScope 或 OpenAI 兼容");
        }
        override = new Settings(next.mode(), modelName, blankToEmpty(next.dashScopeKeyRef()).strip(),
                blankToEmpty(next.baseUrl()).strip(), blankToEmpty(next.completionsPath()).strip(),
                blankToEmpty(next.openAiKeyRef()).strip());
        return override;
    }

    /** 清除运行时覆盖，回到部署配置。 */
    public synchronized void reset() {
        override = null;
        models.update(credentials.modelKey(), credentials.modelBaseUrl(), credentials.modelCompletionsPath(),
                credentials.modelApiKey(), credentials.modelName());
    }

    public Status status() {
        Settings current = override;
        return new Status(current == null ? credentials.mode() : current.mode(),
                current == null ? credentials.modelName() : current.modelName(),
                current != null, current,
                !credentials.modelKey().isBlank(), !credentials.modelApiKey().isBlank(),
                new Deployed(credentials.mode(), credentials.modelName(), credentials.modelBaseUrl(),
                        credentials.modelCompletionsPath(), "", ""));
    }

    /** 引用名为空时回退到部署配置的值；填了引用名就按能力登记的同一套规则解析。 */
    private String resolveKey(String reference, String deployed, String type, String configName) {
        String ref = blankToEmpty(reference).strip();
        if (ref.isBlank()) {
            if (deployed.isBlank()) {
                throw new IllegalArgumentException(type + "未在部署配置中设置（" + configName
                        + "），请填写凭据引用名，或切换到其他运行模式");
            }
            return deployed;
        }
        return credentials.resolve(ref, type);
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value;
    }
}
