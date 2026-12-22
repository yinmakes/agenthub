package io.agenthub.server.skill;

import java.util.List;

/** 供能力或技能层在删除或收紧发布版本可见性前查询引用关系，避免 {@code skill -> agent} 反向依赖。 */
public interface SkillUsage {
    List<String> agentsUsingRelease(String releaseId);

    List<String> otherOwnersAgentsUsingRelease(String releaseId, String ownerId);
}
