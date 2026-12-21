package io.agenthub.server.plugin;

import io.agenthub.runtime.tool.ToolBinding;
import io.agenthub.runtime.tool.builtin.BuiltinTools;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 平台内置基础工具目录：在 Server 侧唯一封装 {@link BuiltinTools}，
 * 供能力校验、智能体配置与前端总览使用，不与外部连接能力或演示测试数据混淆。
 */
@Component
public class BuiltinToolCatalog {
    public record BuiltinToolGroup(String id, String name, String description, List<String> toolNames) {}

    private final List<BuiltinToolGroup> groups = BuiltinTools.catalog().stream()
            .map(group -> new BuiltinToolGroup(group.id(), group.name(), group.description(), group.toolNames()))
            .toList();
    private final Set<String> validIds = BuiltinTools.validIds();

    public List<BuiltinToolGroup> list() {
        return groups;
    }

    public List<String> validateIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new IllegalArgumentException("内置工具组标识不能为空");
        }
        if (ids.stream().distinct().count() != ids.size()) {
            throw new IllegalArgumentException("内置工具组不能重复选择");
        }
        for (String id : ids) {
            if (!validIds.contains(id)) {
                throw new IllegalArgumentException("未知的内置工具组：" + id);
            }
        }
        return List.copyOf(ids);
    }

    public boolean isReservedPrefix(String name) {
        return name != null && name.startsWith(BuiltinTools.PREFIX);
    }

    public List<String> allToolNames() {
        return BuiltinTools.allToolNames();
    }

    public List<String> toolNames(List<String> groupIds) {
        return BuiltinTools.toolNames(groupIds);
    }

    List<ToolBinding> bindings(List<String> groupIds) {
        return BuiltinTools.bindings(groupIds);
    }
}
