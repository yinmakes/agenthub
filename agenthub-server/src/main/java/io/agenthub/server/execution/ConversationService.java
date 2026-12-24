package io.agenthub.server.execution;

import io.agenthub.runtime.api.ConversationTurn;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.execution.ConversationStore.ConversationRow;
import io.agenthub.server.execution.ExecutionService.Run;
import io.agenthub.server.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 多轮对话会话服务：复用 {@link ExecutionService} 驱动每一轮问答，
 * 因此流式 SSE、Trace、Token/耗时统计、取消与 RBAC 隔离全部一致。
 */
@Service
public class ConversationService {
    static final String DEFAULT_TITLE = "新对话";
    static final int MAX_HISTORY_TURNS = 6;
    static final int MAX_HISTORY_CHARS = 8000;
    static final int MAX_USER_TURN_CHARS = 1000;
    static final int MAX_ASSISTANT_TURN_CHARS = 1600;
    private static final String TRUNCATED_SUFFIX = "…（前文已节略）";

    private final ConversationStore conversations;
    private final RunStore runs;
    private final AgentService agents;
    private final ExecutionService execution;

    ConversationService(ConversationStore conversations, RunStore runs,
                        AgentService agents, ExecutionService execution) {
        this.conversations = conversations;
        this.runs = runs;
        this.agents = agents;
        this.execution = execution;
    }

    public List<ConversationSummary> list(String viewerOwnerId, String agentId) {
        return conversations.list(viewerOwnerId, agentId, 50);
    }

    public ConversationSummary create(String agentId, String title, Actor actor) {
        var agent = agents.requireUsable(agentId, actor);
        String ownerId = actor.authEnabled() ? actor.userId() : null;
        String resolvedTitle = normalizeTitle(title, DEFAULT_TITLE);
        long nowEpoch = System.currentTimeMillis();
        String nowIso = Instant.ofEpochMilli(nowEpoch).toString();
        String id = UUID.randomUUID().toString();
        conversations.insert(new ConversationRow(id, resolvedTitle, agent.id(), agent.name(), ownerId,
                nowIso, nowIso, nowEpoch));
        return conversations.require(id);
    }

    public ConversationDetail detail(String id, String viewerOwnerId) {
        ConversationSummary summary = requireOwned(id, viewerOwnerId);
        return new ConversationDetail(summary, runs.listByConversation(id));
    }

    public ConversationSummary rename(String id, String title, String viewerOwnerId) {
        requireOwned(id, viewerOwnerId);
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("对话标题不能为空");
        }
        String normalized = normalizeTitle(title, DEFAULT_TITLE);
        long nowEpoch = System.currentTimeMillis();
        conversations.updateTitle(id, normalized, Instant.ofEpochMilli(nowEpoch).toString(), nowEpoch);
        return conversations.require(id);
    }

    public void delete(String id, String viewerOwnerId) {
        requireOwned(id, viewerOwnerId);
        List<Run> turns = runs.listByConversation(id);
        for (Run turn : turns) {
            if ("QUEUED".equals(turn.status()) || "RUNNING".equals(turn.status())) {
                try {
                    execution.cancel(turn.id(), viewerOwnerId);
                } catch (IllegalArgumentException ignored) {
                    // 并发结束时忽略。
                }
            }
        }
        runs.unlinkConversation(id);
        conversations.delete(id);
    }

    public Run sendMessage(String id, String message, Actor actor) {
        return prepareAndSend(id, null, message, actor, null);
    }

    Run sendMessageForAgent(String id, String expectedAgentId, String message, Actor actor,
                            RunStreamHub.RunListener preListener) {
        return prepareAndSend(id, expectedAgentId, message, actor, preListener);
    }

    SseEmitter sendMessageAndStreamForAgent(String id, String expectedAgentId, String message, Actor actor) {
        PreparedTurn prepared = prepareTurn(id, expectedAgentId, message, actor);
        return execution.enqueueAndStreamForConversation(
                prepared.agentId(), prepared.task(), prepared.ownerId(), id, prepared.history());
    }

    private Run prepareAndSend(String id, String expectedAgentId, String message, Actor actor,
                               RunStreamHub.RunListener preListener) {
        PreparedTurn prepared = prepareTurn(id, expectedAgentId, message, actor);
        return execution.enqueueWithListener(
                prepared.agentId(), prepared.task(), null, null, prepared.ownerId(), id, prepared.history(), preListener);
    }

    private PreparedTurn prepareTurn(String id, String expectedAgentId, String message, Actor actor) {
        String ownerFilter = actor.authEnabled() ? actor.userId() : null;
        ConversationSummary conversation = requireOwned(id, ownerFilter);
        if (expectedAgentId != null && !expectedAgentId.equals(conversation.agentId())) {
            throw new IllegalArgumentException("该对话绑定的智能体与请求路径不匹配");
        }
        agents.requireUsable(conversation.agentId(), actor);
        if (message == null || message.isBlank() || message.length() > 4000) {
            throw new IllegalArgumentException("消息须为 1 至 4000 字符");
        }
        if (runs.hasActiveInConversation(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前对话正在生成回复，请等待完成或先停止生成");
        }
        String trimmed = message.strip();
        List<ConversationTurn> history = buildHistory(runs.listByConversation(id));

        long nowEpoch = System.currentTimeMillis();
        String nowIso = Instant.ofEpochMilli(nowEpoch).toString();
        if (conversation.title() == null || conversation.title().isBlank() || DEFAULT_TITLE.equals(conversation.title())) {
            conversations.updateTitle(id, autoTitle(trimmed), nowIso, nowEpoch);
        } else {
            conversations.touch(id, nowIso, nowEpoch);
        }
        return new PreparedTurn(conversation.agentId(), trimmed, ownerFilter, history);
    }

    private record PreparedTurn(String agentId, String task, String ownerId, List<ConversationTurn> history) {}

    private ConversationSummary requireOwned(String id, String viewerOwnerId) {
        ConversationSummary summary = conversations.require(id);
        if (viewerOwnerId != null && !viewerOwnerId.equals(summary.ownerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问其他用户的对话");
        }
        return summary;
    }

    static List<ConversationTurn> buildHistory(List<Run> turns) {
        if (turns == null || turns.isEmpty()) return List.of();
        var collected = new ArrayList<ConversationTurn>();
        int includedTurns = 0;
        int usedChars = 0;
        for (int i = turns.size() - 1; i >= 0 && includedTurns < MAX_HISTORY_TURNS; i--) {
            Run turn = turns.get(i);
            if (!"SUCCEEDED".equals(turn.status())) continue;
            if (turn.task() == null || turn.task().isBlank()) continue;
            if (turn.output() == null || turn.output().isBlank()) continue;
            String userText = truncate(turn.task().strip(), MAX_USER_TURN_CHARS);
            String assistantText = truncate(turn.output().strip(), MAX_ASSISTANT_TURN_CHARS);
            int turnChars = userText.length() + assistantText.length();
            if (includedTurns > 0 && usedChars + turnChars > MAX_HISTORY_CHARS) {
                break;
            }
            collected.add(ConversationTurn.assistant(assistantText));
            collected.add(ConversationTurn.user(userText));
            usedChars += turnChars;
            includedTurns++;
        }
        Collections.reverse(collected);
        return collected;
    }

    private static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        int keep = Math.max(1, maxChars - TRUNCATED_SUFFIX.length());
        return text.substring(0, keep) + TRUNCATED_SUFFIX;
    }

    private static String normalizeTitle(String title, String fallback) {
        if (title == null || title.isBlank()) return fallback;
        String clean = title.replaceAll("\\s+", " ").strip();
        return clean.length() > 200 ? clean.substring(0, 200) : clean;
    }

    private static String autoTitle(String message) {
        String singleLine = message.replaceAll("\\s+", " ").strip();
        if (singleLine.length() <= 36) return singleLine;
        return singleLine.substring(0, 36) + "…";
    }

    public record ConversationSummary(String id, String title, String agentId, String agentName,
                                      String ownerId, String createdAt, String updatedAt,
                                      long updatedEpochMs, int turnCount, String lastStatus) {}

    public record ConversationDetail(ConversationSummary conversation, List<Run> turns) {}
}
