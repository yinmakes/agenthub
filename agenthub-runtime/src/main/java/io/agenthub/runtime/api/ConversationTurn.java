package io.agenthub.runtime.api;

import java.util.Locale;

/**
 * 单轮对话历史消息，用于在多轮问答中向模型传递上下文。
 */
public record ConversationTurn(String role, String content) {
    public ConversationTurn {
        if (role == null || role.isBlank()) {
            throw new IllegalArgumentException("对话角色不能为空");
        }
        String normalized = role.strip().toLowerCase(Locale.ROOT);
        if (!"user".equals(normalized) && !"assistant".equals(normalized)) {
            throw new IllegalArgumentException("对话角色仅支持 user 或 assistant：" + role);
        }
        role = normalized;
        content = content == null ? "" : content;
    }

    public static ConversationTurn user(String content) {
        return new ConversationTurn("user", content);
    }

    public static ConversationTurn assistant(String content) {
        return new ConversationTurn("assistant", content);
    }
}
