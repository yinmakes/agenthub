package io.agenthub.server.plugin;

import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.runtime.source.QuerySource;
import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.query.QueryTools;
import io.agenthub.server.plugin.CapabilityService.Capability;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * 把一次运行的授权能力与技能版本组装成工具集合。这是唯一同时认识"能力"与"技能查询"的地方：
 * 数据源能力提供连接，技能包里的每个查询定义借助它变成一个工具；其他能力（含自带 SQL 的数据源）按原样装配。
 */
@Service
public class ToolAssembler {
    private final CapabilityConnections connections;

    ToolAssembler(CapabilityConnections connections) {
        this.connections = connections;
    }

    /** 入队前校验唯一性与数据源可用性，返回将出现的工具名，不建立连接。 */
    public List<String> check(List<Capability> granted, SkillPack skill) {
        var names = new ArrayList<String>();
        plan(granted, skill, names, false);
        return names;
    }

    /** 真正装配工具绑定。数据源能力只提供连接，自带 SQL 的除外。 */
    public List<ToolBinding> assemble(List<Capability> granted, SkillPack skill) {
        var names = new ArrayList<String>();
        QuerySource source = plan(granted, skill, names, true);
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
        return bindings;
    }

    /** 规划工具名并检查唯一性；{@code bind} 为 true 时解析数据源连接。 */
    private QuerySource plan(List<Capability> granted, SkillPack skill, List<String> names, boolean bind) {
        var sources = granted.stream().filter(connections::isDataSource).toList();
        if (sources.size() > 1) throw new IllegalArgumentException("一个 Agent 只能绑定一个数据源");
        var queries = skill.queries();
        if (!queries.isEmpty() && sources.isEmpty()) {
            throw new IllegalArgumentException("技能定义了查询，但没有可用的数据源（草稿试跑只能使用演示数据源）");
        }
        granted.stream().filter(capability -> !connections.isDataSource(capability))
                .forEach(capability -> add(names, CapabilityConnections.toolName(capability)));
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
}
