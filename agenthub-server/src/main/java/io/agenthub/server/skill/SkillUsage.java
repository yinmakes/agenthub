package io.agenthub.server.skill;

import java.util.List;

/** 供能力或技能层在删除发布版本前查询引用关系，避免 {@code skill -> agent} 反向依赖。 */
@FunctionalInterface
public interface SkillUsage {
    List<String> agentsUsingRelease(String releaseId);
}
