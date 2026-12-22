package io.agenthub.server.agent;

import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.server.plugin.BuiltinToolCatalog;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.security.AccessControl;
import io.agenthub.server.security.AccessControl.Actor;
import io.agenthub.server.security.AuthService;
import io.agenthub.server.skill.SkillService;
import io.agenthub.server.storage.Catalog;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class AgentService {
    public static final Catalog.Kind<Agent> AGENTS = new Catalog.Kind<>("agent", Agent.class);

    private final Catalog catalog;
    private final SkillService skills;
    private final CapabilityService capabilities;
    private final BuiltinToolCatalog builtinTools;
    private final ModelProfileLookup modelProfiles;
    private final AuthService auth;
    private final boolean dockerSandboxEnabled;

    AgentService(Catalog catalog, SkillService skills, CapabilityService capabilities,
                 BuiltinToolCatalog builtinTools, ModelProfileLookup modelProfiles,
                 AuthService auth,
                 @Value("${agenthub.sandbox.docker.enabled:false}") boolean dockerSandboxEnabled) {
        this.catalog = catalog;
        this.skills = skills;
        this.capabilities = capabilities;
        this.builtinTools = builtinTools;
        this.modelProfiles = modelProfiles;
        this.auth = auth;
        this.dockerSandboxEnabled = dockerSandboxEnabled;
    }

    Agent create(String name, String instructions, String releaseId, List<String> ids,
                 List<String> builtinToolIds, String modelProfileId,
                 String description, List<String> subAgentIds,
                 String visibility, List<String> allowedUserIds, List<String> allowedRoles,
                 Boolean sandboxEnabled,
                 Actor actor) {
        String ownerId = actor.authEnabled() ? actor.userId() : "";
        String vis = AccessControl.normalizeAgentVisibility(visibility, actor.authEnabled());
        List<String> users = AccessControl.RESTRICTED.equals(vis)
                ? AccessControl.normalizeAllowedUsers(allowedUserIds) : List.of();
        List<String> roles = AccessControl.RESTRICTED.equals(vis)
                ? AccessControl.normalizeAllowedRoles(allowedRoles) : List.of();
        var agent = new Agent(UUID.randomUUID().toString(), name, instructions, releaseId,
                grants(ids), builtinTools.validateIds(builtinToolIds), normalizeModelId(modelProfileId),
                normalizeDescription(description), normalizeSubAgents(subAgentIds),
                ownerId, vis, users, roles, Boolean.TRUE.equals(sandboxEnabled));
        check(agent, actor);
        catalog.insert(AGENTS, agent.id(), agent);
        return agent;
    }

    /** 修改已登记的智能体：标识与归属人不变，其余内容重新校验后覆盖。 */
    Agent update(String id, String name, String instructions, String releaseId,
                 List<String> ids, List<String> builtinToolIds, String modelProfileId,
                 String description, List<String> subAgentIds,
                 String visibility, List<String> allowedUserIds, List<String> allowedRoles,
                 Boolean sandboxEnabled,
                 Actor actor) {
        Agent existing = catalog.require(AGENTS, id);
        AccessControl.requireManageable(actor, existing.ownerId(), "无权修改其他用户的智能体");
        String nextVis = (visibility == null || visibility.isBlank())
                ? existing.visibility()
                : AccessControl.normalizeAgentVisibility(visibility, actor.authEnabled());
        List<String> nextUsers = AccessControl.RESTRICTED.equals(nextVis)
                ? (allowedUserIds != null ? AccessControl.normalizeAllowedUsers(allowedUserIds) : existing.allowedUserIds())
                : List.of();
        List<String> nextRoles = AccessControl.RESTRICTED.equals(nextVis)
                ? (allowedRoles != null ? AccessControl.normalizeAllowedRoles(allowedRoles) : existing.allowedRoles())
                : List.of();
        boolean nextSandbox = sandboxEnabled != null ? sandboxEnabled : existing.sandboxEnabled();
        var agent = new Agent(id, name, instructions, releaseId,
                grants(ids), builtinTools.validateIds(builtinToolIds), normalizeModelId(modelProfileId),
                normalizeDescription(description), normalizeSubAgents(subAgentIds),
                existing.ownerId(), nextVis, nextUsers, nextRoles, nextSandbox);
        checkNarrowingForParents(existing, agent, actor);
        check(agent, actor);
        catalog.update(AGENTS, id, agent);
        return agent;
    }

    /** 删除智能体。历史运行保存的是当时的配置快照，不受删除影响；若正被其他总控智能体委派使用则禁止删除。 */
    void delete(String id, Actor actor) {
        Agent existing = catalog.require(AGENTS, id);
        AccessControl.requireManageable(actor, existing.ownerId(), "无权删除其他用户的智能体");
        List<String> parents = referencingSubAgent(id);
        if (!parents.isEmpty()) {
            throw new IllegalArgumentException("智能体正被以下总控智能体委派使用，无法删除：" + String.join("、", parents));
        }
        catalog.delete(AGENTS, id);
    }

    /** 引用了某个能力的智能体名称，用于在删除能力前确认没有悬空引用。 */
    public List<String> referencing(String capabilityId) {
        return list().stream()
                .filter(agent -> agent.capabilityIds() != null && agent.capabilityIds().contains(capabilityId))
                .map(Agent::name).toList();
    }

    /** 引用了某个能力的其他用户的智能体名称。 */
    public List<String> referencingByOtherOwners(String capabilityId, String ownerId) {
        return list().stream()
                .filter(agent -> agent.capabilityIds() != null && agent.capabilityIds().contains(capabilityId))
                .filter(agent -> !AccessControl.sameOwner(agent.ownerId(), ownerId))
                .map(Agent::name).toList();
    }

    /** 引用了某个技能发布版本的智能体名称，用于在删除版本前确认没有悬空引用。 */
    public List<String> referencingRelease(String releaseId) {
        return list().stream()
                .filter(agent -> releaseId.equals(agent.releaseId()))
                .map(Agent::name).toList();
    }

    /** 引用了某个技能发布版本的其他用户的智能体名称。 */
    public List<String> referencingReleaseByOtherOwners(String releaseId, String ownerId) {
        return list().stream()
                .filter(agent -> releaseId.equals(agent.releaseId()))
                .filter(agent -> !AccessControl.sameOwner(agent.ownerId(), ownerId))
                .map(Agent::name).toList();
    }

    /** 指定了某个模型配置的智能体名称，用于在删除模型配置前确认没有悬空引用。 */
    public List<String> referencingModel(String profileId) {
        if (profileId == null || profileId.isBlank()) return List.of();
        return list().stream()
                .filter(agent -> profileId.equals(agent.modelProfileId()))
                .map(Agent::name).toList();
    }

    /** 委派了某个子智能体的总控智能体名称，用于在删除子智能体前确认没有悬空引用。 */
    public List<String> referencingSubAgent(String subAgentId) {
        if (subAgentId == null || subAgentId.isBlank()) return List.of();
        return list().stream()
                .filter(agent -> agent.subAgentIds() != null && agent.subAgentIds().contains(subAgentId))
                .map(Agent::name).toList();
    }

    private void checkNarrowingForParents(Agent existing, Agent candidate, Actor actor) {
        if (!actor.authEnabled() || AccessControl.SHARED.equals(candidate.visibility())) return;
        Map<String, String> roleByUser = new HashMap<>();
        for (AuthService.UserInfo user : auth.listUsers()) {
            roleByUser.put(user.id(), user.role());
        }
        for (Agent parent : list()) {
            if (parent.id().equals(existing.id()) || !parent.subAgentIds().contains(existing.id())) continue;
            if (AccessControl.sameOwner(parent.ownerId(), existing.ownerId())) continue;
            if (parent.ownerId().isBlank()) continue;
            String parentRole = roleByUser.getOrDefault(parent.ownerId(), "BUILDER");
            Actor parentOwner = new Actor(parent.ownerId(), "", parentRole, true);
            if (!canUse(candidate, parentOwner)) {
                throw new IllegalArgumentException("该智能体正被其他用户的总控智能体「" + parent.name() + "」委派使用，无法收紧可见范围");
            }
        }
    }

    private void check(Agent agent, Actor actor) {
        checkText(agent.name(), 80, "Agent 名称须为 1 至 80 字符");
        checkText(agent.instructions(), 4000, "系统指令须为 1 至 4000 字符");
        if (agent.description().length() > 300) {
            throw new IllegalArgumentException("职责说明不能超过 300 字符");
        }
        var release = skills.requireReadableRelease(agent.releaseId(), actor);
        var granted = agent.capabilityIds().stream().map(id -> capabilities.requireReadable(id, actor)).toList();
        long sources = granted.stream().filter(capabilities::isDataSource).count();
        if (sources > 1) throw new IllegalArgumentException("一个 Agent 最多绑定一个数据源能力");
        if (sources == 0 && !release.pack().queries().isEmpty()) {
            throw new IllegalArgumentException("该技能版本定义了查询，请为 Agent 绑定一个数据源能力");
        }
        if (!agent.modelProfileId().isEmpty() && !modelProfiles.exists(agent.modelProfileId())) {
            throw new IllegalArgumentException("指定的模型配置不存在，请重新选择");
        }
        if (AccessControl.RESTRICTED.equals(agent.visibility()) && actor.authEnabled()
                && !agent.allowedUserIds().isEmpty()) {
            Set<String> validUsers = auth.existingUserIds();
            for (String userId : agent.allowedUserIds()) {
                if (!validUsers.contains(userId)) {
                    throw new IllegalArgumentException("授权用户不存在：" + userId);
                }
            }
        }
        if (agent.sandboxEnabled() && !dockerSandboxEnabled) {
            throw new IllegalArgumentException("服务端未启用 Docker 容器沙箱（agenthub.sandbox.docker.enabled=true），暂无法开启");
        }
        checkSubAgents(agent, actor);
    }

    private void checkSubAgents(Agent candidate, Actor actor) {
        List<String> subIds = candidate.subAgentIds();
        if (subIds.isEmpty()) return;
        RunPolicy.validateSubAgents(subIds);
        for (String subId : subIds) {
            if (candidate.id().equals(subId)) {
                throw new IllegalArgumentException("智能体不能委派给自己");
            }
            requireUsable(subId, actor);
        }
        Map<String, List<String>> graph = new HashMap<>();
        for (Agent existing : list()) {
            graph.put(existing.id(), existing.subAgentIds());
        }
        graph.put(candidate.id(), subIds);
        Set<String> visiting = new HashSet<>();
        Set<String> visited = new HashSet<>();
        if (hasCycle(candidate.id(), graph, visiting, visited)) {
            throw new IllegalArgumentException("子智能体委派关系不能形成循环引用");
        }
    }

    private static boolean hasCycle(String node, Map<String, List<String>> graph,
                                    Set<String> visiting, Set<String> visited) {
        if (visiting.contains(node)) return true;
        if (visited.contains(node)) return false;
        visiting.add(node);
        for (String next : graph.getOrDefault(node, List.of())) {
            if (hasCycle(next, graph, visiting, visited)) return true;
        }
        visiting.remove(node);
        visited.add(node);
        return false;
    }

    private static String normalizeModelId(String modelProfileId) {
        return modelProfileId == null ? "" : modelProfileId.strip();
    }

    private static String normalizeDescription(String description) {
        return description == null ? "" : description.strip();
    }

    private static List<String> normalizeSubAgents(List<String> subAgentIds) {
        if (subAgentIds == null || subAgentIds.isEmpty()) return List.of();
        List<String> trimmed = subAgentIds.stream().map(id -> id == null ? null : id.strip()).toList();
        RunPolicy.validateSubAgents(trimmed);
        return List.copyOf(trimmed);
    }

    /** 授权列表先按运行限额校验，再复制成不可变列表；缺失或重复由限额规则报错。 */
    private static List<String> grants(List<String> ids) {
        RunPolicy.validateCapabilities(ids);
        return List.copyOf(ids);
    }

    public boolean canUse(Agent agent, Actor actor) {
        return AccessControl.canUseAgent(actor, agent.ownerId(), agent.visibility(),
                agent.allowedUserIds(), agent.allowedRoles());
    }

    public Agent require(String id) {
        return catalog.require(AGENTS, id);
    }

    public Agent requireUsable(String id, Actor actor) {
        Agent agent = require(id);
        AccessControl.requireUsable(actor, agent.ownerId(), agent.visibility(),
                agent.allowedUserIds(), agent.allowedRoles(), "无权使用该智能体");
        return agent;
    }

    public List<Agent> list() {
        return catalog.list(AGENTS);
    }

    public List<Agent> listFor(Actor actor) {
        return list().stream().filter(agent -> canUse(agent, actor)).toList();
    }

    private static void checkText(String value, int max, String message) {
        if (value == null || value.isBlank() || value.length() > max) throw new IllegalArgumentException(message);
    }

    public record Agent(String id, String name, String instructions, String releaseId,
                        List<String> capabilityIds, List<String> builtinTools, String modelProfileId,
                        String description, List<String> subAgentIds,
                        String ownerId, String visibility,
                        List<String> allowedUserIds, List<String> allowedRoles,
                        boolean sandboxEnabled) {
        public Agent {
            capabilityIds = capabilityIds == null ? List.of() : List.copyOf(capabilityIds);
            builtinTools = builtinTools == null ? List.of() : List.copyOf(builtinTools);
            modelProfileId = modelProfileId == null ? "" : modelProfileId.strip();
            description = description == null ? "" : description.strip();
            subAgentIds = subAgentIds == null ? List.of() : List.copyOf(subAgentIds);
            ownerId = AccessControl.defaultStoredOwner(ownerId);
            visibility = AccessControl.defaultStoredVisibility(visibility);
            allowedUserIds = allowedUserIds == null ? List.of() : List.copyOf(allowedUserIds);
            allowedRoles = allowedRoles == null ? List.of() : List.copyOf(allowedRoles);
        }

        public Agent(String id, String name, String instructions, String releaseId, List<String> capabilityIds) {
            this(id, name, instructions, releaseId, capabilityIds, List.of(), "", "", List.of(),
                    "", AccessControl.SHARED, List.of(), List.of(), false);
        }

        public Agent(String id, String name, String instructions, String releaseId,
                     List<String> capabilityIds, List<String> builtinTools) {
            this(id, name, instructions, releaseId, capabilityIds, builtinTools, "", "", List.of(),
                    "", AccessControl.SHARED, List.of(), List.of(), false);
        }

        public Agent(String id, String name, String instructions, String releaseId,
                     List<String> capabilityIds, List<String> builtinTools, String modelProfileId) {
            this(id, name, instructions, releaseId, capabilityIds, builtinTools, modelProfileId, "", List.of(),
                    "", AccessControl.SHARED, List.of(), List.of(), false);
        }

        public Agent(String id, String name, String instructions, String releaseId,
                     List<String> capabilityIds, List<String> builtinTools, String modelProfileId,
                     String description, List<String> subAgentIds) {
            this(id, name, instructions, releaseId, capabilityIds, builtinTools, modelProfileId,
                    description, subAgentIds, "", AccessControl.SHARED, List.of(), List.of(), false);
        }

        public Agent(String id, String name, String instructions, String releaseId,
                     List<String> capabilityIds, List<String> builtinTools, String modelProfileId,
                     String description, List<String> subAgentIds,
                     String ownerId, String visibility,
                     List<String> allowedUserIds, List<String> allowedRoles) {
            this(id, name, instructions, releaseId, capabilityIds, builtinTools, modelProfileId,
                    description, subAgentIds, ownerId, visibility, allowedUserIds, allowedRoles, false);
        }

        public String routingDescription() {
            if (!description.isBlank()) return description;
            String single = instructions == null ? "" : instructions.replaceAll("\\s+", " ").strip();
            return single.length() > 120 ? single.substring(0, 120) + "…" : single;
        }
    }
}
