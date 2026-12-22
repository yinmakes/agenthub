package io.agenthub.runtime.agentscope;

import io.agenthub.runtime.api.ModelConfig;
import io.agenthub.runtime.api.RunResult;
import io.agenthub.runtime.api.SkillDraftGenerator;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Set;

public final class AgentScopeModels implements SkillDraftGenerator {
    private volatile String dashScopeKey;
    private volatile String openAiBaseUrl;
    private volatile String openAiCompletionsPath;
    private volatile String openAiKey;
    private volatile String modelName;

    public AgentScopeModels(String dashScopeKey, String openAiBaseUrl, String openAiCompletionsPath,
                            String openAiKey, String modelName) {
        update(dashScopeKey, openAiBaseUrl, openAiCompletionsPath, openAiKey, modelName);
    }

    /** 运行时切换模型配置：只影响切换之后的调用，进行中的运行按各自取得的实例继续。 */
    public synchronized void update(String dashScopeKey, String openAiBaseUrl, String openAiCompletionsPath,
                                    String openAiKey, String modelName) {
        this.dashScopeKey = dashScopeKey == null ? "" : dashScopeKey;
        this.openAiBaseUrl = openAiBaseUrl == null ? "" : openAiBaseUrl;
        this.openAiCompletionsPath = openAiCompletionsPath == null ? "" : openAiCompletionsPath;
        this.openAiKey = openAiKey == null ? "" : openAiKey;
        this.modelName = modelName;
    }

    @Override
    public String createDraft(String name, String request, List<String> capabilities) {
        Model model = chatModel();
        if (model == null) {
            String tools = capabilities.isEmpty() ? "（尚无可选能力）" : String.join("、", capabilities);
            return """
                    ---
                    name: %s
                    description: 根据给定目标准备业务技能草稿，供测试与审核。
                    ---
                    # 任务目标
                    %s

                    ## 执行与核验
                    1. 从已授权的能力中选择与目标相关的操作。可选能力：%s。
                    2. 核对输入、数据来源和结果，有缺失就显式说明。
                    3. 按用户要求交付结果。
                    """.formatted(name, request.strip(), tools);
        }
        var responses = model.stream(List.of(
                Msg.builder().role(MsgRole.SYSTEM).textContent("""
                        生成一个可审核的 Agent Skill 草稿。只输出 SKILL.md 全文（不要用 Markdown 代码围栏包装全文），
                        使用 YAML 头部 name 和 description，然后给出清晰执行步骤和验收方法。
                        name 必须是指定值；业务外部调用仅引用给定能力。如目标涉及 Python/Shell 脚本计算或数据处理，
                        可说明在技能包 scripts/ 目录放置脚本，并在启用 Docker 容器沙箱的智能体中通过 execute 工具运行。
                        """).build(),
                Msg.builder().role(MsgRole.USER).textContent("name: " + name + "\n可引用能力: " + capabilities + "\n目标:\n" + request).build()),
                List.of(), GenerateOptions.builder().build()).collectList().block(Duration.ofSeconds(45));
        if (responses == null || responses.isEmpty()) throw new IllegalStateException("模型未返回技能草稿");
        String draft = responses.stream()
                .flatMap(response -> response.getContent() == null ? java.util.stream.Stream.empty() : response.getContent().stream())
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast).map(TextBlock::getText)
                .reduce("", String::concat).strip();
        if (draft.isBlank()) throw new IllegalStateException("模型未返回技能草稿");
        return draft;
    }

    Model forRun(String skillId) {
        return forRun(skillId, null);
    }

    Model forRun(String skillId, ModelConfig override) {
        if (override == null) {
            Model model = chatModel();
            return model != null ? model : new ReportDemoModel(skillId);
        }
        return switch (override.mode()) {
            case "DEMO" -> new ReportDemoModel(skillId);
            case "OPENAI" -> new OpenAiCompatibleModel(override.openAiBaseUrl(), override.openAiCompletionsPath(),
                    override.openAiKey(), override.modelName());
            case "DASHSCOPE" -> DashScopeChatModel.builder().apiKey(override.dashScopeKey())
                    .modelName(override.modelName()).stream(true).build();
            default -> throw new IllegalArgumentException("不支持的模型协议：" + override.mode());
        };
    }

    /** 真实模型的运行结果：模型给出了回答，且被调用的工具没有以失败告终。 */
    RunResult outcome(String output, Set<String> successfulTools, Set<String> failedTools) {
        return outcome(null, output, successfulTools, failedTools);
    }

    RunResult outcome(String resolvedModelName, String output, Set<String> successfulTools, Set<String> failedTools) {
        String recorded = (resolvedModelName == null || resolvedModelName.isBlank()) ? modelName : resolvedModelName;
        return new RunResult(recorded, output, failedTools.isEmpty());
    }

    private Model chatModel() {
        if (!openAiBaseUrl.isBlank()) {
            return new OpenAiCompatibleModel(openAiBaseUrl, openAiCompletionsPath, openAiKey, modelName);
        }
        if (!dashScopeKey.isBlank()) {
            return DashScopeChatModel.builder().apiKey(dashScopeKey).modelName(modelName).stream(true).build();
        }
        return null;
    }
}
