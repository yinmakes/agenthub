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
        var agent = new Agent(UUID.randomUUID().toString(), name, instructions, releaseId, grants(ids));
        check(agent);
        catalog.insert(AGENTS, agent.id(), agent);
        return agent;
    }

    /** 修改已登记的智能体：标识不变，名称、指令、技能版本和能力授权重新校验后覆盖。 */
    Agent update(String id, String name, String instructions, String releaseId, List<String> ids) {
        catalog.require(AGENTS, id);
        var agent = new Agent(id, name, instructions, releaseId, grants(ids));
        check(agent);
        catalog.update(AGENTS, id, agent);
        return agent;
    }

    /** 删除智能体。历史运行保存的是当时的配置快照，不受删除影响。 */
    void delete(String id) {
        catalog.require(AGENTS, id);
        catalog.delete(AGENTS, id);
    }

    /** 引用了某个能力的智能体名称，用于在删除能力前确认没有悬空引用。 */
    public List<String> referencing(String capabilityId) {
        return list().stream()
                .filter(agent -> agent.capabilityIds() != null && agent.capabilityIds().contains(capabilityId))
                .map(Agent::name).toList();
    }

    /** 引用了某个技能发布版本的智能体名称，用于在删除版本前确认没有悬空引用。 */
    public List<String> referencingRelease(String releaseId) {
        return list().stream()
                .filter(agent -> releaseId.equals(agent.releaseId()))
                .map(Agent::name).toList();
    }

    private void check(Agent agent) {
        checkText(agent.name(), 80, "Agent 名称须为 1 至 80 字符");
        checkText(agent.instructions(), 4000, "系统指令须为 1 至 4000 字符");
        var release = skills.requireRelease(agent.releaseId());
        var granted = agent.capabilityIds().stream().map(capabilities::require).toList();
        long sources = granted.stream().filter(capabilities::isDataSource).count();
        if (sources > 1) throw new IllegalArgumentException("一个 Agent 最多绑定一个数据源能力");
        if (sources == 0 && !release.pack().queries().isEmpty()) {
            throw new IllegalArgumentException("该技能版本定义了查询，请为 Agent 绑定一个数据源能力");
        }
    }

    /** 授权列表先按运行限额校验，再复制成不可变列表；缺失或重复由限额规则报错。 */
    private static List<String> grants(List<String> ids) {
        RunPolicy.validateCapabilities(ids);
        return List.copyOf(ids);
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
