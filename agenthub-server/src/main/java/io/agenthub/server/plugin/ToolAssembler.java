package io.agenthub.server.plugin;

import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.runtime.source.QuerySource;
import io.agenthub.runtime.tool.DelegateTool;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.query.QueryTools;
import io.agenthub.server.plugin.CapabilityService.Capability;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * 把一次运行的授权能力、技能版本、内置基础工具与可委派子智能体组装成工具集合。
 * 这是唯一同时认识"能力"与"技能查询"的地方：数据源能力提供连接，技能包里的每个查询定义借助它变成一个工具；
 * 其他能力（含自带 SQL 的数据源）按原样装配；子智能体通过 {@link DelegateTool} 包装为委派工具。
 */
@Service
public class ToolAssembler {
    private final CapabilityConnections connections;
    private final BuiltinToolCatalog builtinTools;

    ToolAssembler(CapabilityConnections connections, BuiltinToolCatalog builtinTools) {
        this.connections = connections;
        this.builtinTools = builtinTools;
    }

    /** 根据子智能体 ID 生成符合 OpenAI/DashScope 规范的委派工具名（仅含字母、数字、下划线，最长 56 字符）。 */
    public static String delegateToolName(String agentId) {
        String raw = agentId == null ? "" : agentId.replaceAll("[^a-zA-Z0-9_]+", "_")
                .replaceAll("^_+|_+$", "");
        if (raw.isEmpty()) raw = "specialist";
        String candidate = DelegateTool.PREFIX + raw;
        return candidate.length() <= 56 ? candidate : candidate.substring(0, 56).replaceAll("_+$", "");
    }

    /** 入队前校验唯一性与数据源可用性，返回将出现的工具名，不建立连接。 */
    public List<String> check(List<Capability> granted, SkillPack skill) {
        return check(granted, skill, List.of(), List.of());
    }

    public List<String> check(List<Capability> granted, SkillPack skill, List<String> builtinToolIds) {
        return check(granted, skill, builtinToolIds, List.of());
    }

    public List<String> check(List<Capability> granted, SkillPack skill, List<String> builtinToolIds,
                              List<SubAgentSpec> subAgents) {
        var names = new ArrayList<String>();
        plan(granted, skill, builtinToolIds, subAgents, names, false);
        return names;
    }

    /** 真正装配工具绑定。数据源能力只提供连接，自带 SQL 的除外。 */
    public List<ToolBinding> assemble(List<Capability> granted, SkillPack skill) {
        return assemble(granted, skill, List.of(), List.of(), null);
    }

    public List<ToolBinding> assemble(List<Capability> granted, SkillPack skill, List<String> builtinToolIds) {
        return assemble(granted, skill, builtinToolIds, List.of(), null);
    }

    public List<ToolBinding> assemble(List<Capability> granted, SkillPack skill, List<String> builtinToolIds,
                                      List<SubAgentSpec> subAgents, SubAgentInvoker invoker) {
        var names = new ArrayList<String>();
        QuerySource source = plan(granted, skill, builtinToolIds, subAgents, names, true);
        var bindings = new ArrayList<ToolBinding>();
        for (Capability capability : granted) {
            if (!connections.isDataSource(capability) || connections.hasCustomQuery(capability)) {
                bindings.add(connections.binding(capability));
            }
        }
        if (source != null) {
            bindings.addAll(QueryTools.baseTools(source, connections.adhocQuery()));
            for (var query : skill.queries()) bindings.add(QueryTools.skillQuery(query, source));
        }
        bindings.addAll(builtinTools.bindings(builtinToolIds));
        if (subAgents != null && !subAgents.isEmpty() && invoker != null) {
            for (SubAgentSpec spec : subAgents) {
                String desc = "委派给领域专家【" + spec.agentName() + "】："
                        + (spec.description() == null || spec.description().isBlank() ? "处理该领域专业问题" : spec.description())
                        + "。若专家返回了 chart 图表块或关键数据表格，最终汇总时请原样保留。";
                bindings.add(DelegateTool.binding(spec.toolName(), desc,
                        (task, context) -> invoker.invoke(spec.agentId(), task, context)));
            }
        }
        return bindings;
    }

    /** 规划工具名并检查唯一性；{@code bind} 为 true 时解析数据源连接。 */
    private QuerySource plan(List<Capability> granted, SkillPack skill, List<String> builtinToolIds,
                             List<SubAgentSpec> subAgents, List<String> names, boolean bind) {
        var sources = granted.stream().filter(connections::isDataSource).toList();
        if (sources.size() > 1) throw new IllegalArgumentException("一个 Agent 只能绑定一个数据源");
        var queries = skill.queries();
        if (!queries.isEmpty() && sources.isEmpty()) {
            throw new IllegalArgumentException("技能定义了查询，但没有可用的数据源（草稿试跑只能使用演示数据源）");
        }
        granted.stream().filter(capability -> !connections.isDataSource(capability))
                .forEach(capability -> add(names, CapabilityConnections.toolName(capability)));
        builtinTools.toolNames(builtinToolIds).forEach(name -> add(names, name));
        if (subAgents != null) {
            subAgents.forEach(spec -> add(names, spec.toolName()));
        }
        if (sources.isEmpty()) return null;
        connections.dataSourceToolNames().forEach(name -> add(names, name));
        sources.stream().filter(connections::hasCustomQuery).forEach(capability -> add(names, capability.id()));
        queries.forEach(query -> add(names, query.name()));
        return bind ? connections.dataSource(sources.getFirst()) : null;
    }

    private static void add(List<String> names, String name) {
        for (String existing : names) {
            if (existing.equals(name)) throw new IllegalArgumentException("工具名重复：" + name);
        }
        names.add(name);
    }

    public record SubAgentSpec(String toolName, String agentId, String agentName, String description) {}

    @FunctionalInterface
    public interface SubAgentInvoker {
        String invoke(String agentId, String task, String context) throws Exception;
    }
}
