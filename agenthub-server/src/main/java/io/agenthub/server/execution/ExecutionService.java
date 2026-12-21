package io.agenthub.server.execution;

import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.agent.AgentService.Agent;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.ToolAssembler;
import io.agenthub.server.skill.SkillService;
import io.agenthub.server.skill.SkillService.Release;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class ExecutionService implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionService.class);

    private final RunStore store;
    private final RunStreamHub streams;
    private final AgentService agents;
    private final SkillService skills;
    private final CapabilityService capabilities;
    private final ToolAssembler tools;
    private final ThreadPoolTaskExecutor executor;
    private final RunExecutor runtime;
    private final Path workspace;
    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

    ExecutionService(RunStore store, RunStreamHub streams, AgentService agents, SkillService skills,
                     CapabilityService capabilities, ToolAssembler tools, ThreadPoolTaskExecutor executor,
                     RunExecutor runtime, @Value("${agenthub.workspace}") String workDir) {
        this.store = store;
        this.streams = streams;
        this.agents = agents;
        this.skills = skills;
        this.capabilities = capabilities;
        this.tools = tools;
        this.executor = executor;
        this.runtime = runtime;
        this.workspace = Path.of(workDir).toAbsolutePath().normalize();
    }

    @Override
    public void run(ApplicationArguments args) {
        store.migrateLegacyRuns();
        int interrupted = store.interruptActive("服务重启时运行中断，可重新发起", Instant.now().toString());
        if (interrupted > 0) {
            LOG.info("Marked {} interrupted runs after restart", interrupted);
        }
    }

    public List<RunSummary> recent() {
        return recentForOwner(null);
    }

    public List<RunSummary> recentForOwner(String ownerId) {
        return store.recent(null, null, null, 25, null, ownerId);
    }

    public List<RunSummary> list(String status, String agentId, String query, int limit, Long before) {
        return list(status, agentId, query, limit, before, null);
    }

    public List<RunSummary> list(String status, String agentId, String query, int limit, Long before, String ownerId) {
        return store.recent(status, agentId, query, limit, before, ownerId);
    }

    public Run find(String id) {
        return store.require(id);
    }

    public Run findForUser(String id, String ownerId) {
        Run run = store.require(id);
        if (ownerId != null && !ownerId.equals(run.ownerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看其他用户的运行记录");
        }
        return run;
    }

    public SseEmitter stream(String id, String viewerOwnerId) {
        Run current = findForUser(id, viewerOwnerId);
        return streams.subscribe(id, current);
    }

    public Run cancel(String id, String viewerOwnerId) {
        Run existing = findForUser(id, viewerOwnerId);
        if (!List.of("QUEUED", "RUNNING").contains(existing.status())) {
            throw new IllegalArgumentException("运行已结束，无法取消");
        }
        ActiveRun active = activeRuns.get(id);
        if (active != null) {
            active.cancelled.set(true);
            Future<?> future = active.future;
            if (future != null) future.cancel(true);
            if (active.finalized.compareAndSet(false, true)) {
                long durationMs = Math.max(0L, (System.nanoTime() - active.createdNanos) / 1_000_000L);
                store.complete(id, "CANCELLED", null, null, "运行已手动取消",
                        Instant.now().toString(), durationMs, null, null, null);
                Run cancelled = store.require(id);
                streams.publishDone(id, cancelled);
                activeRuns.remove(id, active);
                return cancelled;
            }
            return store.require(id);
        }
        store.complete(id, "CANCELLED", null, null, "运行已手动取消",
                Instant.now().toString(), 0L, null, null, null);
        Run cancelled = store.require(id);
        streams.publishDone(id, cancelled);
        return cancelled;
    }

    public Run enqueue(String agentId, String task, String draftName) {
        return enqueue(agentId, task, draftName, null, null);
    }

    public Run enqueue(String agentId, String task, String draftName, String evalRunId, String ownerId) {
        if (task == null || task.isBlank() || task.length() > 4000) {
            throw new IllegalArgumentException("任务须为 1 至 4000 字符");
        }
        var agent = agents.require(agentId);
        var release = skills.requireRelease(agent.releaseId());
        boolean draftRun = draftName != null && !draftName.isBlank();
        if (draftRun) {
            var draft = skills.requireDraft(draftName);
            release = new Release(null, draft.name(), draft.pack(), null);
        }
        List<Capability> grantedTools = agent.capabilityIds().stream()
                .map(capabilities::require)
                .filter(capability -> RunPolicy.allowsSource(draftRun, capability.source())).toList();
        this.tools.check(grantedTools, release.pack());
        long nowEpoch = System.currentTimeMillis();
        var run = new Run(UUID.randomUUID().toString(), "QUEUED", task, Instant.ofEpochMilli(nowEpoch).toString(),
                new RunSnapshot(agent, release, grantedTools), List.of(), null, null, null,
                null, null, null, null, null, null, evalRunId, ownerId, draftRun);
        store.insertQueued(run, nowEpoch);
        var active = new ActiveRun();
        activeRuns.put(run.id(), active);
        try {
            active.future = executor.submit(() -> execute(run, active));
        } catch (RejectedExecutionException e) {
            activeRuns.remove(run.id(), active);
            store.complete(run.id(), "FAILED", null, null, "运行队列已满，请稍后重试",
                    Instant.now().toString(), 0L, null, null, null);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "运行队列已满，请稍后重试");
        }
        return run;
    }

    private void execute(Run queued, ActiveRun active) {
        if (active.cancelled.get() || active.finalized.get()) {
            activeRuns.remove(queued.id(), active);
            return;
        }
        long startNanos = System.nanoTime();
        String startedAt = Instant.now().toString();
        var seq = new AtomicInteger(0);
        try {
            store.markRunning(queued.id(), startedAt);
            streams.publishStatus(queued.id(), "RUNNING");
            var snapshot = queued.spec();
            var spec = new RunSpec(workspace.resolve(queued.id()), queued.id(), snapshot.agent().instructions(),
                    snapshot.release().pack(), queued.task());
            var result = runtime.execute(spec, snapshot.tools(),
                    trace -> {
                        if (active.cancelled.get()) return;
                        try {
                            store.appendEvent(queued.id(), seq.incrementAndGet(), trace);
                        } catch (Exception ex) {
                            LOG.warn("Failed to persist trace event for run {}", queued.id(), ex);
                        }
                        streams.publishTrace(queued.id(), trace);
                    },
                    (replyId, delta) -> {
                        if (!active.cancelled.get()) {
                            streams.publishDelta(queued.id(), replyId, delta);
                        }
                    });
            if (active.finalized.compareAndSet(false, true)) {
                long durationMs = result.durationMs() != null
                        ? result.durationMs()
                        : Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                if (active.cancelled.get()) {
                    store.complete(queued.id(), "CANCELLED", null, null, "运行已手动取消",
                            Instant.now().toString(), durationMs, null, null, null);
                } else {
                    store.complete(queued.id(), result.complete() ? "SUCCEEDED" : "FAILED",
                            result.model(), result.output(), result.complete() ? null : "运行中有工具未成功",
                            Instant.now().toString(), durationMs,
                            result.inputTokens(), result.outputTokens(), result.totalTokens());
                }
                streams.publishDone(queued.id(), store.require(queued.id()));
            }
        } catch (Exception e) {
            if (active.finalized.compareAndSet(false, true)) {
                long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                if (active.cancelled.get() || isInterrupted(e)) {
                    LOG.info("Agent run {} cancelled", queued.id());
                    store.complete(queued.id(), "CANCELLED", null, null, "运行已手动取消",
                            Instant.now().toString(), durationMs, null, null, null);
                } else {
                    LOG.warn("Agent run {} failed", queued.id(), e);
                    store.complete(queued.id(), "FAILED", null, null, "执行失败：" + rootMessage(e),
                            Instant.now().toString(), durationMs, null, null, null);
                }
                streams.publishDone(queued.id(), store.require(queued.id()));
            }
        } finally {
            activeRuns.remove(queued.id(), active);
        }
    }

    private static boolean isInterrupted(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            if (cursor instanceof InterruptedException) return true;
            cursor = cursor.getCause();
        }
        return Thread.currentThread().isInterrupted();
    }

    private static String rootMessage(Exception e) {
        Throwable cause = e;
        while (cause.getCause() != null) cause = cause.getCause();
        String message = cause.getMessage();
        if (message == null || message.isBlank()) message = cause.getClass().getSimpleName();
        message = message.replaceAll("\\s+", " ").strip();
        return message.substring(0, Math.min(200, message.length()));
    }

    private static final class ActiveRun {
        final long createdNanos = System.nanoTime();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        volatile Future<?> future;
    }

    public record RunSnapshot(Agent agent, Release release, List<Capability> tools) {}

    public record RunSummary(String id, String status, String task, String createdAt,
                             String agentId, String agentName, String model,
                             Long durationMs, Integer inputTokens, Integer outputTokens, Integer totalTokens,
                             String evalRunId, String ownerId, Boolean isDraft, Long createdEpochMs) {}

    public record Run(String id, String status, String task, String createdAt, RunSnapshot spec,
                      List<RunEvent> trace, String model, String output, String error,
                      String startedAt, String finishedAt, Long durationMs,
                      Integer inputTokens, Integer outputTokens, Integer totalTokens,
                      String evalRunId, String ownerId, Boolean isDraft) {}
}
