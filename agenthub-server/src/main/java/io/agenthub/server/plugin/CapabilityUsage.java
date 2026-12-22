package io.agenthub.server.plugin;

import java.util.List;

/**
 * 某个能力当前被哪些智能体引用。删除能力前需要这个答案，
 * 但能力层不直接依赖智能体包，实现由 config 装配。
 */
public interface CapabilityUsage {
    /** 引用了该能力的智能体名称；没有被引用时返回空列表。 */
    List<String> agentsUsing(String capabilityId);

    /** 引用了该能力的其他用户的智能体名称；用于从共享收紧为私有时检查悬空引用。 */
    List<String> otherOwnersAgentsUsing(String capabilityId, String ownerId);
}
