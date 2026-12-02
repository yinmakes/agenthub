package io.agenthub.server.credential;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 运行时凭据：一部分是部署配置里的固定项，另一部分按能力登记时填写的引用名在绑定时解析。
 * 引用名就是部署配置中的属性名或环境变量名（如 {@code ORDER_API_TOKEN}），实际值永远只在进程内存里出现。
 */
@Component
public class RuntimeCredentials {
    private static final java.util.regex.Pattern REFERENCE = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");

    private final String modelKey;
    private final String modelName;
    private final String modelBaseUrl;
    private final String modelCompletionsPath;
    private final String modelApiKey;
    private final String httpToken;
    private final String mcpToken;
    private final String jdbcUser;
    private final String jdbcPassword;
    private final transient Environment environment;

    RuntimeCredentials(@Value("${agenthub.dashscope-key}") String modelKey,
                       @Value("${agenthub.model}") String modelName,
                       @Value("${agenthub.model-base-url}") String modelBaseUrl,
                       @Value("${agenthub.model-completions-path}") String modelCompletionsPath,
                       @Value("${agenthub.model-api-key}") String modelApiKey,
                       @Value("${agenthub.http-token}") String httpToken,
                       @Value("${agenthub.mcp-token}") String mcpToken,
                       @Value("${agenthub.query.user}") String jdbcUser,
                       @Value("${agenthub.query.password}") String jdbcPassword,
                       Environment environment) {
        this.modelKey = modelKey;
        this.modelName = modelName;
        this.modelBaseUrl = modelBaseUrl == null ? "" : modelBaseUrl;
        this.modelCompletionsPath = modelCompletionsPath;
        this.modelApiKey = modelApiKey;
        this.httpToken = httpToken;
        this.mcpToken = mcpToken;
        this.jdbcUser = jdbcUser;
        this.jdbcPassword = jdbcPassword;
        this.environment = environment;
    }

    public String modelKey() {
        return modelKey;
    }

    public String modelName() {
        return modelName;
    }

    public String modelBaseUrl() {
        return modelBaseUrl;
    }

    public String modelCompletionsPath() {
        return modelCompletionsPath;
    }

    public String modelApiKey() {
        return modelApiKey;
    }

    public String mode() {
        if (!modelBaseUrl.isBlank()) return "OPENAI";
        return modelKey.isBlank() ? "DEMO" : "DASHSCOPE";
    }

    public String httpToken() {
        return httpToken;
    }

    public String mcpToken() {
        return mcpToken;
    }

    public String jdbcUser() {
        return jdbcUser;
    }

    public String jdbcPassword() {
        return jdbcPassword;
    }

    /** 按引用名从部署配置取凭据；引用名为空返回空串，引用未定义或值为空则报错。 */
    public String resolve(String reference, String type) {
        if (reference == null || reference.isBlank()) return "";
        String name = reference.strip().replaceAll("^\\$\\{", "").replaceAll("}$", "");
        if (!REFERENCE.matcher(name).matches()) {
            throw new IllegalArgumentException(type + " 凭据引用名无效：" + reference);
        }
        String value = environment.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("部署配置中没有定义 " + name + "，请先在启动环境中设置该" + type + "凭据");
        }
        return value;
    }
}
