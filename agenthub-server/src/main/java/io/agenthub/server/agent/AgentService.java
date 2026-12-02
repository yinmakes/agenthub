package io.agenthub.server.agent;

import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.skill.SkillService;
import io.agenthub.server.storage.Catalog;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class AgentService {
    public static final Catalog.Kind<Agent> AGENTS = new Catalog.Kind<>("agent", Agent.class);

    private final Catalog catalog;
    private final SkillService skills;
    private final CapabilityService capabilities;

    AgentService(Catalog catalog, SkillService skills, CapabilityService capabilities) {
        this.catalog = catalog;
        this.skills = skills;
        this.capabilities = capabilities;
    }

    Agent create(String name, String instructions, String releaseId, List<String> ids) {
        checkText(name, 80, "Agent 名称须为 1 至 80 字符");
        checkText(instructions, 4000, "系统指令须为 1 至 4000 字符");
        var release = skills.requireRelease(releaseId);
        RunPolicy.validateCapabilities(ids);
        var granted = ids.stream().map(capabilities::require).toList();
        long sources = granted.stream().filter(capabilities::isDataSource).count();
        if (sources > 1) throw new IllegalArgumentException("一个 Agent 最多绑定一个数据源能力");
        if (sources == 0 && !release.pack().queries().isEmpty()) {
            throw new IllegalArgumentException("该技能版本定义了查询，请为 Agent 绑定一个数据源能力");
        }
        var agent = new Agent(UUID.randomUUID().toString(), name, instructions, releaseId, List.copyOf(ids));
        catalog.insert(AGENTS, agent.id(), agent);
        return agent;
    }

    public Agent require(String id) {
        return catalog.require(AGENTS, id);
    }

    public List<Agent> list() {
        return catalog.list(AGENTS);
    }

    private static void checkText(String value, int max, String message) {
        if (value == null || value.isBlank() || value.length() > max) throw new IllegalArgumentException(message);
    }

    public record Agent(String id, String name, String instructions, String releaseId, List<String> capabilityIds) {}
}
