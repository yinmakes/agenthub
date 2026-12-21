package io.agenthub.server.execution;

import io.agenthub.runtime.api.RunEvent;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 进程内运行事件 SSE 广播中心。向订阅者推送 snapshot / status / trace / delta / done 事件。
 */
@Component
class RunStreamHub {
    private static final long STREAM_TIMEOUT_MS = Duration.ofMinutes(4).toMillis();
    private final ConcurrentHashMap<String, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();

    SseEmitter subscribe(String runId, ExecutionService.Run initialState) {
        var emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        if (!List.of("QUEUED", "RUNNING").contains(initialState.status())) {
            try {
                emitter.send(SseEmitter.event().name("done").data(initialState));
            } catch (IOException | IllegalStateException ignored) {
                // 客户端可能已断开
            }
            emitter.complete();
            return emitter;
        }
        Set<SseEmitter> set = subscribers.computeIfAbsent(runId, k -> ConcurrentHashMap.newKeySet());
        set.add(emitter);
        Runnable cleanup = () -> remove(runId, set, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());
        send(runId, set, emitter, "snapshot", initialState);
        return emitter;
    }

    void publishStatus(String runId, String status) {
        broadcast(runId, "status", Map.of("status", status));
    }

    void publishTrace(String runId, RunEvent event) {
        broadcast(runId, "trace", event);
    }

    void publishDelta(String runId, String replyId, String text) {
        broadcast(runId, "delta", Map.of("replyId", replyId == null ? "" : replyId, "text", text));
    }

    void publishDone(String runId, ExecutionService.Run finalRun) {
        Set<SseEmitter> set = subscribers.remove(runId);
        if (set == null || set.isEmpty()) return;
        for (SseEmitter emitter : set) {
            try {
                emitter.send(SseEmitter.event().name("done").data(finalRun));
            } catch (IOException | IllegalStateException ignored) {
                // 忽略已断开的订阅者
            } finally {
                try {
                    emitter.complete();
                } catch (IllegalStateException ignored) {
                    // 忽略重复关闭
                }
            }
        }
    }

    @PreDestroy
    void closeAll() {
        var keys = List.copyOf(subscribers.keySet());
        for (String key : keys) {
            Set<SseEmitter> set = subscribers.remove(key);
            if (set == null) continue;
            for (SseEmitter emitter : set) {
                try {
                    emitter.complete();
                } catch (IllegalStateException ignored) {
                    // 忽略
                }
            }
        }
    }

    private void broadcast(String runId, String name, Object payload) {
        Set<SseEmitter> set = subscribers.get(runId);
        if (set == null || set.isEmpty()) return;
        for (SseEmitter emitter : set) {
            send(runId, set, emitter, name, payload);
        }
    }

    private void send(String runId, Set<SseEmitter> set, SseEmitter emitter, String name, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(name).data(payload));
        } catch (IOException | IllegalStateException e) {
            remove(runId, set, emitter);
        }
    }

    private void remove(String runId, Set<SseEmitter> set, SseEmitter emitter) {
        set.remove(emitter);
        if (set.isEmpty()) {
            subscribers.remove(runId, set);
        }
    }
}
