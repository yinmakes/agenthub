package io.agenthub.runtime.agentscope;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import reactor.core.publisher.Flux;

/**
 * 离线演示模型：不调用任何模型服务，按固定顺序调用本次运行中可用的演示工具，
 * 用于在没有模型凭据时验证"技能加载 → 工具调用 → 结果汇总"的链路。
 */
final class ReportDemoModel implements Model {
    private static final Pattern STATION = Pattern.compile("(?i)\\bST-[A-Z0-9]+\\b");
    private static final String LOAD_SKILL = "load_skill_through_path";
    static final List<String> DEMO_STEPS = List.of(LOAD_SKILL, "production_by_station", "preview_report");

    private final String skillId;
    private final Set<String> available = ConcurrentHashMap.newKeySet();

    ReportDemoModel(String skillId) {
        this.skillId = skillId;
    }

    @Override public String getModelName() { return "agenthub-offline-demo"; }

    /** 本次运行中实际提供的演示步骤；成功判定只要求这些步骤全部执行成功。 */
    Set<String> availableSteps() { return Set.copyOf(available); }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        String request = messages.stream().filter(message -> message.getRole() == MsgRole.USER)
                .map(Msg::getTextContent).findFirst().orElse("");
        var station = STATION.matcher(request);
        String code = station.find() ? station.group().toUpperCase(Locale.ROOT) : "ST-001";
        var results = messages.stream().flatMap(message -> message.getContent().stream())
                .filter(ToolResultBlock.class::isInstance).map(ToolResultBlock.class::cast).toList();
        var attempted = results.stream().map(ToolResultBlock::getName).toList();
        for (String tool : DEMO_STEPS) {
            boolean provided = tools.stream().anyMatch(schema -> tool.equals(schema.getName()));
            if (provided) available.add(tool);
            if (provided && !attempted.contains(tool)) {
                Map<String, Object> args = tool.equals(LOAD_SKILL)
                        ? Map.of("skillId", skillId, "path", "SKILL.md") : Map.of("station", code);
                return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString())
                        .content(List.of(ToolUseBlock.builder().id(UUID.randomUUID().toString())
                                .name(tool).input(args).build())).finishReason("tool_calls").build());
            }
        }
        List<String> lines = new ArrayList<>();
        lines.add("离线演示 · " + code + " 生产报表");
        lines.add("已执行的工具：" + String.join("、", attempted));
        results.stream().filter(result -> !LOAD_SKILL.equals(result.getName())).forEach(result ->
                lines.add(result.getName() + " → " + result.getOutput().stream().filter(TextBlock.class::isInstance)
                        .map(TextBlock.class::cast).map(TextBlock::getText).reduce("", String::concat)));
        if (!attempted.containsAll(available) || results.stream().anyMatch(result -> HarnessRuntime.failed(result.getState()))) {
            lines.add("报表演示需要加载技能，并成功执行本次可用的数据工具。");
        }
        return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString())
                .content(List.of(TextBlock.builder().text(String.join("\n\n", lines)).build()))
                .finishReason("stop").build());
    }
}
