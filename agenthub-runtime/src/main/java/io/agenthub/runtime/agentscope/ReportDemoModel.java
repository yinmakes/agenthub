package io.agenthub.runtime.agentscope;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * 用于在没有模型凭据时验证"技能加载 → 工具调用 → 统计/图表 → 结果汇总"的完整链路。
 */
final class ReportDemoModel implements Model {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern STATION = Pattern.compile("(?i)\\bST-[A-Z0-9]+\\b");
    private static final String LOAD_SKILL = "load_skill_through_path";
    static final List<String> DEMO_STEPS = List.of(LOAD_SKILL, "production_by_station", "preview_report");
    private static final List<String> ANALYTICS_BASE = List.of(
            LOAD_SKILL, "station_summary", "util_table_stats", "util_render_chart");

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
        var currentTurnMessages = messagesAfterLastUser(messages);
        var results = currentTurnMessages.stream().flatMap(message -> message.getContent().stream())
                .filter(ToolResultBlock.class::isInstance).map(ToolResultBlock.class::cast).toList();
        var attempted = results.stream().map(ToolResultBlock::getName).toList();

        String request = messages.stream().filter(message -> message.getRole() == MsgRole.USER)
                .map(Msg::getTextContent).reduce((a, b) -> b).orElse("");

        if (isCoordinatorDemo(tools)) {
            return streamCoordinator(request, tools, results, attempted);
        }

        if (isAnalyticsDemo(tools)) {
            return streamAnalytics(request, tools, results, attempted);
        }

        var station = STATION.matcher(request);
        String code = station.find() ? station.group().toUpperCase(Locale.ROOT) : "ST-001";
        for (String tool : DEMO_STEPS) {
            boolean provided = tools.stream().anyMatch(schema -> tool.equals(schema.getName()));
            if (provided) available.add(tool);
            if (provided && !attempted.contains(tool)) {
                Map<String, Object> args = tool.equals(LOAD_SKILL)
                        ? Map.of("skillId", skillId, "path", "SKILL.md") : Map.of("station", code);
                return toolCall(tool, args);
            }
        }
        List<String> lines = new ArrayList<>();
        lines.add("离线演示 · " + code + " 生产报表");
        lines.add("已执行的工具：" + String.join("、", attempted));
        results.stream().filter(result -> !LOAD_SKILL.equals(result.getName())).forEach(result ->
                lines.add(result.getName() + " → " + textOf(result)));
        if (!attempted.containsAll(available) || results.stream().anyMatch(result -> HarnessRuntime.failed(result.getState()))) {
            lines.add("报表演示需要加载技能，并成功执行本次可用的数据工具。");
        }
        return textReply(String.join("\n\n", lines));
    }

    private static List<Msg> messagesAfterLastUser(List<Msg> messages) {
        int lastUser = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).getRole() == MsgRole.USER) lastUser = i;
        }
        return lastUser < 0 ? messages : messages.subList(lastUser + 1, messages.size());
    }

    private boolean isCoordinatorDemo(List<ToolSchema> tools) {
        return tools.stream().anyMatch(s -> s.getName() != null && s.getName().startsWith("delegate_"));
    }

    private Flux<ChatResponse> streamCoordinator(String request, List<ToolSchema> tools,
                                                 List<ToolResultBlock> results, List<String> attempted) {
        boolean hasLoadSkill = hasTool(tools, LOAD_SKILL);
        if (hasLoadSkill) available.add(LOAD_SKILL);
        if (hasLoadSkill && !attempted.contains(LOAD_SKILL)) {
            return toolCall(LOAD_SKILL, Map.of("skillId", skillId, "path", "SKILL.md"));
        }
        List<ToolSchema> delegates = tools.stream()
                .filter(s -> s.getName() != null && s.getName().startsWith("delegate_"))
                .toList();
        for (ToolSchema delegate : delegates) {
            available.add(delegate.getName());
            if (!attempted.contains(delegate.getName())) {
                return toolCall(delegate.getName(), Map.of("task", request));
            }
        }
        List<String> lines = new ArrayList<>();
        lines.add("## 综合运营总控汇总（离线演示）");
        lines.add("已实时调度 **" + delegates.size() + "** 位领域专家协同完成本次任务：");
        for (ToolSchema delegate : delegates) {
            String output = findOutput(results, delegate.getName(), "（无返回内容）");
            lines.add("### " + delegate.getName() + "\n\n" + output);
        }
        lines.add("> 提示：当前为离线演示模式，切换真实大模型后总控将根据问题动态决定单专家或并发多专家委派，并做深度交叉分析。");
        return textReply(String.join("\n\n", lines));
    }

    private boolean isAnalyticsDemo(List<ToolSchema> tools) {
        return ANALYTICS_BASE.stream().allMatch(step -> hasTool(tools, step));
    }

    private static boolean hasTool(List<ToolSchema> tools, String name) {
        return tools.stream().anyMatch(s -> name.equals(s.getName()));
    }

    private Flux<ChatResponse> streamAnalytics(String request, List<ToolSchema> tools,
                                               List<ToolResultBlock> results, List<String> attempted) {
        boolean wantPie = (request.contains("饼图") || request.contains("占比")) && hasTool(tools, "region_breakdown");
        boolean wantLine = !wantPie && (request.contains("趋势") || request.contains("折线")) && hasTool(tools, "daily_trend");

        if (wantPie) {
            return streamPieAnalytics(results, attempted);
        }
        if (wantLine) {
            return streamTrendAnalytics(results, attempted);
        }
        return streamBarAnalytics(results, attempted);
    }

    private Flux<ChatResponse> streamPieAnalytics(List<ToolResultBlock> results, List<String> attempted) {
        List<String> steps = List.of(LOAD_SKILL, "region_breakdown", "util_table_stats", "util_render_chart");
        available.addAll(steps);
        if (!attempted.contains(LOAD_SKILL)) {
            return toolCall(LOAD_SKILL, Map.of("skillId", skillId, "path", "SKILL.md"));
        }
        if (!attempted.contains("region_breakdown")) {
            return toolCall("region_breakdown", Map.of());
        }
        String rowsJson = findOutput(results, "region_breakdown", "[]");
        if (!attempted.contains("util_table_stats")) {
            return toolCall("util_table_stats", Map.of(
                    "rowsJson", rowsJson,
                    "valueColumn", "total_tons",
                    "groupBy", "region"));
        }
        if (!attempted.contains("util_render_chart")) {
            return toolCall("util_render_chart", Map.of(
                    "rowsJson", rowsJson,
                    "chartType", "pie",
                    "title", "各片区产量占比分布",
                    "xColumn", "region",
                    "yColumn", "total_tons",
                    "unit", "吨"));
        }
        String statsText = findOutput(results, "util_table_stats", "{}");
        String chartBlock = findOutput(results, "util_render_chart", "");
        List<String> lines = new ArrayList<>();
        lines.add("## 各片区近 7 天产量占比分析（离线演示）");
        lines.add(summaryLine(statsText, "个片区"));
        if (!chartBlock.isBlank()) lines.add(chartBlock);
        lines.add(buildRegionTable(rowsJson));
        lines.add("> 提示：当前为离线演示模式，配置并切换真实大模型后可支持任意自然语言追问与多维下钻。");
        return textReply(String.join("\n\n", lines));
    }

    private Flux<ChatResponse> streamTrendAnalytics(List<ToolResultBlock> results, List<String> attempted) {
        List<String> steps = List.of(LOAD_SKILL, "daily_trend", "util_table_stats", "util_render_chart");
        available.addAll(steps);
        if (!attempted.contains(LOAD_SKILL)) {
            return toolCall(LOAD_SKILL, Map.of("skillId", skillId, "path", "SKILL.md"));
        }
        if (!attempted.contains("daily_trend")) {
            return toolCall("daily_trend", Map.of());
        }
        String rowsJson = findOutput(results, "daily_trend", "[]");
        if (!attempted.contains("util_table_stats")) {
            return toolCall("util_table_stats", Map.of(
                    "rowsJson", rowsJson,
                    "valueColumn", "total_tons"));
        }
        if (!attempted.contains("util_render_chart")) {
            return toolCall("util_render_chart", Map.of(
                    "rowsJson", rowsJson,
                    "chartType", "line",
                    "title", "近 7 天日产量变化趋势",
                    "xColumn", "report_date",
                    "yColumn", "total_tons",
                    "unit", "吨"));
        }
        String statsText = findOutput(results, "util_table_stats", "{}");
        String chartBlock = findOutput(results, "util_render_chart", "");
        List<String> lines = new ArrayList<>();
        lines.add("## 近 7 天日产量变化趋势（离线演示）");
        lines.add(summaryLine(statsText, "天"));
        if (!chartBlock.isBlank()) lines.add(chartBlock);
        lines.add("> 提示：当前为离线演示模式，配置并切换真实大模型后可支持按站点对比与异常归因追问。");
        return textReply(String.join("\n\n", lines));
    }

    private Flux<ChatResponse> streamBarAnalytics(List<ToolResultBlock> results, List<String> attempted) {
        available.addAll(ANALYTICS_BASE);
        if (!attempted.contains(LOAD_SKILL)) {
            return toolCall(LOAD_SKILL, Map.of("skillId", skillId, "path", "SKILL.md"));
        }
        if (!attempted.contains("station_summary")) {
            return toolCall("station_summary", Map.of());
        }
        String rowsJson = findOutput(results, "station_summary", "[]");
        if (!attempted.contains("util_table_stats")) {
            return toolCall("util_table_stats", Map.of(
                    "rowsJson", rowsJson,
                    "valueColumn", "total_tons",
                    "groupBy", "station"));
        }
        if (!attempted.contains("util_render_chart")) {
            return toolCall("util_render_chart", Map.of(
                    "rowsJson", rowsJson,
                    "chartType", "bar",
                    "title", "各采油站近 7 天总产量对比",
                    "xColumn", "station",
                    "yColumn", "total_tons",
                    "unit", "吨"));
        }

        String statsText = findOutput(results, "util_table_stats", "{}");
        String chartBlock = findOutput(results, "util_render_chart", "");

        List<String> lines = new ArrayList<>();
        lines.add("## 各采油站近 7 天产量分析（离线演示）");
        lines.add(summaryLine(statsText, "个站点"));
        if (!chartBlock.isBlank()) lines.add(chartBlock);
        lines.add(buildMarkdownTable(rowsJson));
        lines.add("> 提示：当前为离线演示模式，配置并切换真实大模型后可支持任意自然语言追问、趋势折线图与片区占比饼图。");
        return textReply(String.join("\n\n", lines));
    }

    private static String findOutput(List<ToolResultBlock> results, String toolName, String fallback) {
        return results.stream().filter(r -> toolName.equals(r.getName()))
                .map(ReportDemoModel::textOf).findFirst().orElse(fallback);
    }

    private static String summaryLine(String statsText, String unitLabel) {
        try {
            JsonNode stats = JSON.readTree(statsText);
            return "共统计 **" + stats.path("validCount").asInt() + "** " + unitLabel + "，总产量 **"
                    + stats.path("sum").asText("0") + " 吨**，均值 **"
                    + stats.path("avg").asText("0") + " 吨**（最高 "
                    + stats.path("max").asText("0") + " 吨 / 最低 "
                    + stats.path("min").asText("0") + " 吨）。";
        } catch (Exception ignored) {
            return "已执行查询、统计与图表生成。";
        }
    }

    private static String buildMarkdownTable(String rowsJson) {
        try {
            List<Map<String, Object>> rows = JSON.readValue(rowsJson, new TypeReference<>() {});
            if (rows.isEmpty()) return "";
            var sb = new StringBuilder();
            sb.append("| 站点 | 片区 | 总产量（吨） | 目标（吨） | 达成率（%） | 停机时长（h） |\n");
            sb.append("| --- | --- | --- | --- | --- | --- |");
            for (Map<String, Object> row : rows) {
                sb.append("\n| ")
                        .append(col(row, "station")).append(" | ")
                        .append(col(row, "region")).append(" | ")
                        .append(col(row, "total_tons")).append(" | ")
                        .append(col(row, "target_tons")).append(" | ")
                        .append(col(row, "achievement_pct")).append(" | ")
                        .append(col(row, "total_downtime_hours")).append(" |");
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String buildRegionTable(String rowsJson) {
        try {
            List<Map<String, Object>> rows = JSON.readValue(rowsJson, new TypeReference<>() {});
            if (rows.isEmpty()) return "";
            var sb = new StringBuilder();
            sb.append("| 片区 | 总产量（吨） | 目标（吨） | 站点数 |\n");
            sb.append("| --- | --- | --- | --- |");
            for (Map<String, Object> row : rows) {
                sb.append("\n| ")
                        .append(col(row, "region")).append(" | ")
                        .append(col(row, "total_tons")).append(" | ")
                        .append(col(row, "target_tons")).append(" | ")
                        .append(col(row, "station_count")).append(" |");
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String col(Map<String, Object> row, String name) {
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue() == null ? "—" : String.valueOf(entry.getValue());
            }
        }
        return "—";
    }

    private static String textOf(ToolResultBlock result) {
        return result.getOutput().stream().filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast).map(TextBlock::getText).reduce("", String::concat);
    }

    private static Flux<ChatResponse> toolCall(String name, Map<String, Object> args) {
        return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString())
                .content(List.of(ToolUseBlock.builder().id(UUID.randomUUID().toString())
                        .name(name).input(args).build())).finishReason("tool_calls").build());
    }

    private static Flux<ChatResponse> textReply(String text) {
        String id = UUID.randomUUID().toString();
        List<String> chunks = splitChunks(text);
        List<ChatResponse> responses = new ArrayList<>(chunks.size() + 1);
        for (String chunk : chunks) {
            responses.add(ChatResponse.builder().id(id)
                    .content(List.of(TextBlock.builder().text(chunk).build())).build());
        }
        responses.add(ChatResponse.builder().id(id)
                .content(List.of())
                .finishReason("stop").build());
        return Flux.fromIterable(responses);
    }

    private static List<String> splitChunks(String text) {
        if (text == null || text.isEmpty()) return List.of("");
        List<String> parts = new ArrayList<>();
        String[] paragraphs = text.split("(?<=\\n\\n)");
        for (String para : paragraphs) {
            if (para.length() <= 60 || para.contains("```")) {
                parts.add(para);
                continue;
            }
            for (int i = 0; i < para.length(); i += 40) {
                parts.add(para.substring(i, Math.min(para.length(), i + 40)));
            }
        }
        return parts.isEmpty() ? List.of(text) : parts;
    }
}
