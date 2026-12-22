package io.agenthub.server.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.runtime.api.ConversationTurn;
import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.agent.AgentService.Agent;
import io.agenthub.server.security.AccessControl;
import io.agenthub.server.security.AccessControl.Actor;
import io.agenthub.server.security.ApiKeyService.ApiKeySummary;
import io.agenthub.server.security.AuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 对外开放的 API Key 接入入口（{@code /api/v1/**}），同时支持：
 * <ul>
 *   <li>AgentHub 原生智能体调用（同步 JSON / SSE 事件流，可选 {@code conversationId} 多轮记忆）</li>
 *   <li>OpenAI 兼容接口（{@code GET /api/v1/models}、{@code POST /api/v1/chat/completions}，同步 / SSE 流式）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
class OpenApiController {
    private static final int MAX_HISTORY_TURNS = 6;
    private static final int MAX_HISTORY_CHARS = 8000;
    private static final long STREAM_TIMEOUT_MS = Duration.ofMinutes(4).toMillis();

    private final AgentService agents;
    private final ExecutionService execution;
    private final ConversationService conversations;
    private final ObjectMapper json;

    OpenApiController(AgentService agents, ExecutionService execution,
                      ConversationService conversations, ObjectMapper json) {
        this.agents = agents;
        this.execution = execution;
        this.conversations = conversations;
        this.json = json;
    }

    @GetMapping("/agents")
    List<OpenAgent> listAgents(HttpServletRequest request) {
        ApiKeySummary key = requireKey(request);
        Actor actor = AccessControl.actor(request);
        return agents.listFor(actor).stream()
                .filter(agent -> key.allowsAgent(agent.id()))
                .map(agent -> new OpenAgent(
                        agent.id(), agent.name(), agent.routingDescription(), agent.visibility(),
                        agent.subAgentIds() == null ? 0 : agent.subAgentIds().size()))
                .toList();
    }

    @GetMapping("/models")
    Map<String, Object> listModels(HttpServletRequest request) {
        ApiKeySummary key = requireKey(request);
        Actor actor = AccessControl.actor(request);
        long nowSec = Instant.now().getEpochSecond();
        var data = agents.listFor(actor).stream()
                .filter(agent -> key.allowsAgent(agent.id()))
                .map(agent -> Map.<String, Object>of(
                        "id", agent.id(),
                        "object", "model",
                        "created", nowSec,
                        "owned_by", "agenthub",
                        "name", agent.name(),
                        "description", agent.routingDescription()))
                .toList();
        return Map.of("object", "list", "data", data);
    }

    @PostMapping("/agents/{agentId}/invoke")
    ResponseEntity<?> invoke(@PathVariable String agentId, @RequestBody InvokeRequest body,
                             HttpServletRequest request) {
        ApiKeySummary key = requireKey(request);
        Actor actor = AccessControl.actor(request);
        Agent agent = requireAgentAllowed(key, agentId, actor);
        String prompt = firstNonBlank(body.input(), body.task());
        if (prompt == null || prompt.isBlank() || prompt.length() > 4000) {
            throw new IllegalArgumentException("输入内容（input 或 task）须为 1 至 4000 字符");
        }
        String convId = body.conversationId() == null || body.conversationId().isBlank()
                ? null : body.conversationId().strip();
        List<ConversationTurn> history = convId != null ? List.of() : toHistory(body.history());

        if (Boolean.TRUE.equals(body.stream())) {
            SseEmitter emitter;
            if (convId != null) {
                ExecutionService.Run run = conversations.sendMessageForAgent(convId, agent.id(), prompt, actor, null);
                String ownerFilter = actor.isAdmin() ? null : actor.userId();
                emitter = execution.stream(run.id(), ownerFilter);
            } else {
                emitter = execution.enqueueAndStream(agent.id(), prompt, history, actor);
            }
            return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter);
        }

        ExecutionService.Run queued = convId != null
                ? conversations.sendMessageForAgent(convId, agent.id(), prompt, actor, null)
                : execution.enqueueForOpenApi(agent.id(), prompt, history, actor, null);
        ExecutionService.Run finished = execution.awaitCompletion(queued.id(), RunPolicy.RUN_TIMEOUT.plusSeconds(15));
        UsageSummary usage = new UsageSummary(
                finished.inputTokens(), finished.outputTokens(), finished.totalTokens());
        return ResponseEntity.ok(new InvokeResponse(
                finished.id(), agent.id(), agent.name(), finished.conversationId(),
                finished.status(), finished.output(), finished.error(), finished.model(),
                finished.durationMs(), usage, finished.trace()));
    }

    @PostMapping("/chat/completions")
    ResponseEntity<?> chatCompletions(@RequestBody ChatCompletionRequest body, HttpServletRequest request) {
        ApiKeySummary key = requireKey(request);
        Actor actor = AccessControl.actor(request);
        if (body.model() == null || body.model().isBlank()) {
            throw new IllegalArgumentException("请通过 model 字段指定要调用的智能体 ID");
        }
        Agent agent = requireAgentAllowed(key, body.model().strip(), actor);
        ParsedMessages parsed = parseMessages(body.messages());

        if (Boolean.TRUE.equals(body.stream())) {
            var emitter = new SseEmitter(STREAM_TIMEOUT_MS);
            var createdSec = Instant.now().getEpochSecond();
            var sawDelta = new AtomicBoolean(false);
            var roleSent = new AtomicBoolean(false);
            var closed = new AtomicBoolean(false);
            var completionId = new AtomicReference<>("chatcmpl-");

            var listener = new RunStreamHub.RunListener() {
                @Override
                public void onDelta(String replyId, String text) {
                    if (closed.get() || text == null || text.isEmpty()) return;
                    sawDelta.set(true);
                    sendRoleOnce();
                    sendChunk(emitter, completionId.get(), createdSec, agent.id(),
                            Map.of("content", text), null, null, closed);
                }

                @Override
                public void onDone(ExecutionService.Run finalRun) {
                    if (!closed.compareAndSet(false, true)) return;
                    try {
                        String id = "chatcmpl-" + finalRun.id();
                        sendRoleOnceWithId(id);
                        if ("SUCCEEDED".equals(finalRun.status())) {
                            if (!sawDelta.get() && finalRun.output() != null && !finalRun.output().isEmpty()) {
                                sendChunkRaw(emitter, id, createdSec, agent.id(),
                                        Map.of("content", finalRun.output()), null, null);
                            }
                            sendChunkRaw(emitter, id, createdSec, agent.id(),
                                    Map.of(), "stop", openAiUsage(finalRun));
                        } else {
                            String errText = finalRun.error() == null || finalRun.error().isBlank()
                                    ? "智能体执行失败" : finalRun.error();
                            sendChunkRaw(emitter, id, createdSec, agent.id(),
                                    Map.of("content", "\n[ERROR] " + errText), "stop", openAiUsage(finalRun));
                        }
                        emitter.send(SseEmitter.event().data("[DONE]", MediaType.TEXT_PLAIN));
                    } catch (IOException | IllegalStateException ignored) {
                        // 客户端可能已断开
                    } finally {
                        try {
                            emitter.complete();
                        } catch (IllegalStateException ignored) {
                            // 忽略
                        }
                    }
                }

                private void sendRoleOnce() {
                    sendRoleOnceWithId(completionId.get());
                }

                private void sendRoleOnceWithId(String id) {
                    if (roleSent.compareAndSet(false, true)) {
                        sendChunk(emitter, id, createdSec, agent.id(),
                                Map.of("role", "assistant", "content", ""), null, null, closed);
                    }
                }
            };

            ExecutionService.Run queued = execution.enqueueForOpenApi(
                    agent.id(), parsed.task(), parsed.history(), actor, listener);
            completionId.set("chatcmpl-" + queued.id());
            emitter.onTimeout(() -> closed.set(true));
            emitter.onError(ex -> closed.set(true));
            return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter);
        }

        ExecutionService.Run queued = execution.enqueueForOpenApi(
                agent.id(), parsed.task(), parsed.history(), actor, null);
        ExecutionService.Run finished = execution.awaitCompletion(queued.id(), RunPolicy.RUN_TIMEOUT.plusSeconds(15));
        if (!"SUCCEEDED".equals(finished.status())) {
            String message = finished.error() == null || finished.error().isBlank() ? "智能体执行失败" : finished.error();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, message);
        }
        var response = new LinkedHashMap<String, Object>();
        response.put("id", "chatcmpl-" + finished.id());
        response.put("object", "chat.completion");
        response.put("created", Instant.now().getEpochSecond());
        response.put("model", agent.id());
        response.put("choices", List.of(Map.of(
                "index", 0,
                "message", Map.of("role", "assistant", "content", finished.output() == null ? "" : finished.output()),
                "finish_reason", "stop")));
        Map<String, Object> usage = openAiUsage(finished);
        if (usage != null) {
            response.put("usage", usage);
        }
        response.put("agenthub_run_id", finished.id());
        return ResponseEntity.ok(response);
    }

    @GetMapping("/runs/{id}")
    ExecutionService.Run getRun(@PathVariable String id, HttpServletRequest request) {
        Actor actor = AccessControl.actor(request);
        String ownerFilter = actor.isAdmin() ? null : actor.userId();
        return execution.findForUser(id, ownerFilter);
    }

    private void sendChunk(SseEmitter emitter, String id, long created, String model,
                           Map<String, Object> delta, String finishReason, Map<String, Object> usage,
                           AtomicBoolean closed) {
        if (closed.get()) return;
        try {
            sendChunkRaw(emitter, id, created, model, delta, finishReason, usage);
        } catch (IOException | IllegalStateException e) {
            closed.set(true);
        }
    }

    private void sendChunkRaw(SseEmitter emitter, String id, long created, String model,
                              Map<String, Object> delta, String finishReason, Map<String, Object> usage)
            throws IOException {
        var choice = new LinkedHashMap<String, Object>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);
        var chunk = new LinkedHashMap<String, Object>();
        chunk.put("id", id);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", created);
        chunk.put("model", model);
        chunk.put("choices", List.of(choice));
        if (usage != null) {
            chunk.put("usage", usage);
        }
        emitter.send(SseEmitter.event().data(json.writeValueAsString(chunk), MediaType.TEXT_PLAIN));
    }

    private static Map<String, Object> openAiUsage(ExecutionService.Run run) {
        if (run.inputTokens() == null && run.outputTokens() == null && run.totalTokens() == null) {
            return null;
        }
        int prompt = run.inputTokens() == null ? 0 : run.inputTokens();
        int completion = run.outputTokens() == null ? 0 : run.outputTokens();
        int total = run.totalTokens() == null ? (prompt + completion) : run.totalTokens();
        return Map.of("prompt_tokens", prompt, "completion_tokens", completion, "total_tokens", total);
    }

    private static ApiKeySummary requireKey(HttpServletRequest request) {
        Object attr = request.getAttribute(AuthFilter.API_KEY_ATTR);
        if (!(attr instanceof ApiKeySummary key)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "无效或已过期的 API Key");
        }
        return key;
    }

    private Agent requireAgentAllowed(ApiKeySummary key, String agentId, Actor actor) {
        if (!key.allowsAgent(agentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前 API Key 未授权调用该智能体");
        }
        return agents.requireUsable(agentId, actor);
    }

    private static ParsedMessages parseMessages(List<MessageItem> messages) {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("messages 不能为空");
        }
        int lastUserIdx = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            MessageItem item = messages.get(i);
            if (item != null && "user".equalsIgnoreCase(item.role()) && item.content() != null && !item.content().isBlank()) {
                lastUserIdx = i;
                break;
            }
        }
        if (lastUserIdx < 0) {
            throw new IllegalArgumentException("messages 中至少需要一条非空 user 消息");
        }
        String task = messages.get(lastUserIdx).content().strip();
        if (task.length() > 4000) {
            throw new IllegalArgumentException("用户消息长度不能超过 4000 字符");
        }
        List<MessageItem> prior = lastUserIdx == 0 ? List.of() : messages.subList(0, lastUserIdx);
        return new ParsedMessages(task, toHistory(prior));
    }

    private static List<ConversationTurn> toHistory(List<MessageItem> items) {
        if (items == null || items.isEmpty()) return List.of();
        var collected = new ArrayList<ConversationTurn>();
        int usedChars = 0;
        int maxMessages = MAX_HISTORY_TURNS * 2;
        for (int i = items.size() - 1; i >= 0 && collected.size() < maxMessages; i--) {
            MessageItem item = items.get(i);
            if (item == null || item.role() == null || item.content() == null || item.content().isBlank()) continue;
            String role = item.role().strip().toLowerCase();
            if (!"user".equals(role) && !"assistant".equals(role)) continue;
            String content = item.content().strip();
            if (content.length() > 1600) content = content.substring(0, 1600);
            if (!collected.isEmpty() && usedChars + content.length() > MAX_HISTORY_CHARS) break;
            collected.add("assistant".equals(role) ? ConversationTurn.assistant(content) : ConversationTurn.user(content));
            usedChars += content.length();
        }
        Collections.reverse(collected);
        return collected;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.strip();
        if (b != null && !b.isBlank()) return b.strip();
        return null;
    }

    private record ParsedMessages(String task, List<ConversationTurn> history) {}

    record MessageItem(String role, String content) {}

    record InvokeRequest(String input, String task, String conversationId,
                         List<MessageItem> history, Boolean stream) {}

    record ChatCompletionRequest(String model, List<MessageItem> messages, Boolean stream) {}

    record UsageSummary(Integer inputTokens, Integer outputTokens, Integer totalTokens) {}

    record InvokeResponse(String runId, String agentId, String agentName, String conversationId,
                          String status, String output, String error, String model,
                          Long durationMs, UsageSummary usage, List<RunEvent> trace) {}

    record OpenAgent(String id, String name, String description, String visibility, int subAgentCount) {}
}
