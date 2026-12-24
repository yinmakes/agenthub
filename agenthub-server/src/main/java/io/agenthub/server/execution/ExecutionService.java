package io.agenthub.server.execution;

import io.agenthub.runtime.api.ConversationTurn;
import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.agent.AgentService.Agent;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.ToolAssembler;
import io.agenthub.server.plugin.ToolAssembler.SubAgentInvoker;
import io.agenthub.server.plugin.ToolAssembler.SubAgentSpec;
import io.agenthub.server.security.AccessControl.Actor;
import io.agenthub.server.skill.SkillService;
import io.agenthub.server.skill.SkillService.Release;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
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
    private static final int MAX_DELEGATE_OUTPUT_CHARS = 12_000;
    private static final long MIN_REMAINING_BUDGET_NANOS = 2_000_000_000L;
    private static final Pattern UUID_DIR = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final RunStore store;
    private final RunStreamHub streams;
    private final AgentService agents;
    private final SkillService skills;
    private final CapabilityService capabilities;
    private final ToolAssembler tools;
    private final ThreadPoolTaskExecutor executor;
    private final RunExecutor runtime;
    private final Path workspace;
    private final boolean dockerSandboxEnabled;
    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

    ExecutionService(RunStore store, RunStreamHub streams, AgentService agents, SkillService skills,
                     CapabilityService capabilities, ToolAssembler tools, ThreadPoolTaskExecutor executor,
                     RunExecutor runtime, @Value("${agenthub.workspace}") String workDir,
                     @Value("${agenthub.sandbox.docker.enabled:false}") boolean dockerSandboxEnabled) {
        this.store = store;
        this.streams = streams;
        this.agents = agents;
        this.skills = skills;
        this.capabilities = capabilities;
        this.tools = tools;
        this.executor = executor;
        this.runtime = runtime;
        this.workspace = Path.of(workDir).toAbsolutePath().normalize();
        this.dockerSandboxEnabled = dockerSandboxEnabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        store.migrateLegacyRuns();
        int interrupted = store.interruptActive("服务重启时运行中断，可重新发起", Instant.now().toString());
        if (interrupted > 0) {
            LOG.info("Marked {} interrupted runs after restart", interrupted);
        }
        cleanupStaleWorkspaces();
    }

    private void cleanupStaleWorkspaces() {
        if (!Files.isDirectory(workspace)) return;
        int cleaned = 0;
        try (Stream<Path> entries = Files.list(workspace)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                if (!Files.isDirectory(entry) || !UUID_DIR.matcher(name).matches()) continue;
                try (Stream<Path> walk = Files.walk(entry)) {
                    for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                    cleaned++;
                } catch (IOException e) {
                    LOG.warn("Failed to clean stale workspace directory {}", entry, e);
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to scan workspace directory {}", workspace, e);
        }
        if (cleaned > 0) {
            LOG.info("Cleaned {} stale run workspace directories", cleaned);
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
            cancelActiveTree(id, active);
            return store.require(id);
        }
        store.complete(id, "CANCELLED", null, null, "运行已手动取消",
                Instant.now().toString(), 0L, null, null, null);
        Run cancelled = store.require(id);
        streams.publishDone(id, cancelled);
        return cancelled;
    }

    private void cancelActiveTree(String runId, ActiveRun active) {
        active.cancelled.set(true);
        // 先级联取消所有活跃子运行，确保父运行中断时子专家不会变成孤儿任务。
        for (ActiveRun child : List.copyOf(active.children)) {
            cancelActiveTree(child.runId, child);
        }
        Future<?> future = active.future;
        if (future != null) future.cancel(true);
        Thread thread = active.runnerThread;
        if (thread != null) thread.interrupt();
        if (active.finalized.compareAndSet(false, true)) {
            long durationMs = Math.max(0L, (System.nanoTime() - active.createdNanos) / 1_000_000L);
            store.complete(runId, "CANCELLED", null, null, "运行已手动取消",
                    Instant.now().toString(), durationMs, null, null, null);
            Run cancelled = store.require(runId);
            streams.publishDone(runId, cancelled);
            activeRuns.remove(runId, active);
        }
    }

    public Run enqueue(String agentId, String task, String draftName) {
        return enqueue(agentId, task, draftName, null, null);
    }

    public Run enqueueForActor(String agentId, String task, String draftName, Actor actor) {
        agents.requireUsable(agentId, actor);
        boolean draftRun = draftName != null && !draftName.isBlank();
        if (draftRun) {
            if (actor.isViewer()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "使用者无权试跑技能草稿");
            }
            skills.requireReadableDraft(draftName.strip(), actor);
        }
        return enqueue(agentId, task, draftName, null, actor.authEnabled() ? actor.userId() : null);
    }

    public Run enqueue(String agentId, String task, String draftName, String evalRunId, String ownerId) {
        return enqueue(agentId, task, draftName, evalRunId, ownerId, null, List.of());
    }

    public Run enqueue(String agentId, String task, String draftName, String evalRunId, String ownerId,
                       String conversationId, List<ConversationTurn> history) {
        return enqueueInternal(agentId, task, draftName, evalRunId, ownerId, conversationId, history, null, null).run();
    }

    Run enqueueWithListener(String agentId, String task, String draftName, String evalRunId, String ownerId,
                            String conversationId, List<ConversationTurn> history,
                            RunStreamHub.RunListener preListener) {
        return enqueueInternal(agentId, task, draftName, evalRunId, ownerId, conversationId, history, preListener, null).run();
    }

    Run enqueueForOpenApi(String agentId, String task, List<ConversationTurn> history, Actor actor,
                          RunStreamHub.RunListener preListener) {
        agents.requireUsable(agentId, actor);
        String ownerId = actor.authEnabled() ? actor.userId() : null;
        return enqueueInternal(agentId, task, null, null, ownerId, null, history, preListener, null).run();
    }

    SseEmitter enqueueAndStream(String agentId, String task, List<ConversationTurn> history, Actor actor) {
        agents.requireUsable(agentId, actor);
        String ownerId = actor.authEnabled() ? actor.userId() : null;
        return enqueueInternal(agentId, task, null, null, ownerId, null, history, null, Boolean.TRUE).emitter();
    }

    SseEmitter enqueueAndStreamForConversation(String agentId, String task, String ownerId,
                                               String conversationId, List<ConversationTurn> history) {
        return enqueueInternal(agentId, task, null, null, ownerId, conversationId, history, null, Boolean.TRUE).emitter();
    }

    Run awaitCompletion(String runId, Duration timeout) {
        var future = new CompletableFuture<Run>();
        RunStreamHub.RunListener listener = new RunStreamHub.RunListener() {
            @Override
            public void onDone(Run finalRun) {
                future.complete(finalRun);
            }
        };
        streams.addListener(runId, listener);
        try {
            Run current = store.require(runId);
            if (!List.of("QUEUED", "RUNNING").contains(current.status())) {
                return current;
            }
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "智能体执行超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "等待智能体结果时中断");
        } catch (ExecutionException e) {
            throw new IllegalStateException("等待智能体结果失败", e.getCause());
        } finally {
            streams.removeListener(runId, listener);
        }
    }

    private EnqueueOutcome enqueueInternal(String agentId, String task, String draftName, String evalRunId, String ownerId,
                                           String conversationId, List<ConversationTurn> history,
                                           RunStreamHub.RunListener preListener, Boolean attachEmitter) {
        if (task == null || task.isBlank() || task.length() > 4000) {
            throw new IllegalArgumentException("任务须为 1 至 4000 字符");
        }
        var agent = agents.require(agentId);
        if (agent.sandboxEnabled() && !dockerSandboxEnabled) {
            throw new IllegalArgumentException("该智能体启用了 Docker 容器沙箱，但服务端未开启 agenthub.sandbox.docker.enabled");
        }
        var release = skills.requireRelease(agent.releaseId());
        boolean draftRun = draftName != null && !draftName.isBlank();
        if (draftRun) {
            var draft = skills.requireDraft(draftName);
            release = new Release(null, draft.name(), draft.pack(), null);
        }
        List<Capability> grantedTools = agent.capabilityIds().stream()
                .map(capabilities::require)
                .filter(capability -> RunPolicy.allowsSource(draftRun, capability.source())).toList();
        List<SubAgentSpec> subAgents = resolveSubAgents(agent);
        this.tools.check(grantedTools, release.pack(), agent.builtinTools(), subAgents);
        long nowEpoch = System.currentTimeMillis();
        var run = new Run(UUID.randomUUID().toString(), "QUEUED", task, Instant.ofEpochMilli(nowEpoch).toString(),
                new RunSnapshot(agent, release, grantedTools, subAgents), List.of(), null, null, null,
                null, null, null, null, null, null, evalRunId, ownerId, draftRun, conversationId,
                null, 0, List.of());
        store.insertQueued(run, nowEpoch);
        if (preListener != null) {
            streams.addListener(run.id(), preListener);
            preListener.onQueued(run.id());
        }
        SseEmitter emitter = Boolean.TRUE.equals(attachEmitter)
                ? streams.registerBeforeStart(run.id(), run)
                : null;
        long deadlineNanos = System.nanoTime() + RunPolicy.RUN_TIMEOUT.toNanos();
        var active = new ActiveRun(run.id(), deadlineNanos, new AtomicInteger(0));
        activeRuns.put(run.id(), active);
        List<ConversationTurn> safeHistory = history == null ? List.of() : List.copyOf(history);
        try {
            active.future = executor.submit(() -> executeInline(run, active, safeHistory, true));
        } catch (RejectedExecutionException e) {
            activeRuns.remove(run.id(), active);
            streams.removeListener(run.id(), preListener);
            store.complete(run.id(), "FAILED", null, null, "运行队列已满，请稍后重试",
                    Instant.now().toString(), 0L, null, null, null);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "运行队列已满，请稍后重试");
        }
        return new EnqueueOutcome(run, emitter);
    }

    private record EnqueueOutcome(Run run, SseEmitter emitter) {}

    private List<SubAgentSpec> resolveSubAgents(Agent agent) {
        List<String> subIds = agent.subAgentIds();
        if (subIds == null || subIds.isEmpty()) return List.of();
        List<SubAgentSpec> specs = new ArrayList<>(subIds.size());
        Set<String> usedNames = new HashSet<>();
        for (String subId : subIds) {
            Agent child = agents.require(subId);
            String baseName = ToolAssembler.delegateToolName(child.id());
            String toolName = baseName;
            int suffix = 2;
            while (!usedNames.add(toolName)) {
                String tail = "_" + suffix++;
                String head = baseName.length() + tail.length() > 56
                        ? baseName.substring(0, 56 - tail.length())
                        : baseName;
                toolName = head + tail;
            }
            specs.add(new SubAgentSpec(toolName, child.id(), child.name(), child.routingDescription()));
        }
        return List.copyOf(specs);
    }

    private String executeSubAgent(Run parentRun, ActiveRun parentActive, String childAgentId,
                                   String task, String context) {
        if (parentActive.cancelled.get()) {
            throw new IllegalStateException("父运行已取消");
        }
        if (parentRun.depth() >= RunPolicy.MAX_DELEGATION_DEPTH) {
            throw new IllegalStateException("已达到最大委派深度上限（" + RunPolicy.MAX_DELEGATION_DEPTH + "）");
        }
        if (parentActive.delegationCount.incrementAndGet() > RunPolicy.MAX_DELEGATIONS_PER_RUN) {
            throw new IllegalStateException("单次运行最多委派 " + RunPolicy.MAX_DELEGATIONS_PER_RUN + " 次子智能体");
        }
        long remainingNanos = parentActive.deadlineNanos - System.nanoTime();
        if (remainingNanos <= MIN_REMAINING_BUDGET_NANOS) {
            throw new IllegalStateException("父运行剩余超时时间不足，无法继续委派专家");
        }

        Agent childAgent = agents.require(childAgentId);
        if (childAgent.sandboxEnabled() && !dockerSandboxEnabled) {
            throw new IllegalArgumentException("子智能体【" + childAgent.name() + "】启用了 Docker 容器沙箱，但服务端未开启 agenthub.sandbox.docker.enabled");
        }
        Release childRelease = skills.requireRelease(childAgent.releaseId());
        boolean draftRun = Boolean.TRUE.equals(parentRun.isDraft());
        List<Capability> childCaps = childAgent.capabilityIds().stream()
                .map(capabilities::require)
                .filter(capability -> RunPolicy.allowsSource(draftRun, capability.source())).toList();
        List<SubAgentSpec> childSubAgents = parentRun.depth() + 1 < RunPolicy.MAX_DELEGATION_DEPTH
                ? resolveSubAgents(childAgent)
                : List.of();
        this.tools.check(childCaps, childRelease.pack(), childAgent.builtinTools(), childSubAgents);

        String childTask = (context == null || context.isBlank())
                ? task
                : "任务：\n" + task + "\n\n来自总控的背景信息：\n" + context;
        if (childTask.length() > 4000) {
            childTask = childTask.substring(0, 4000);
        }

        long nowEpoch = System.currentTimeMillis();
        var childRun = new Run(UUID.randomUUID().toString(), "QUEUED", childTask, Instant.ofEpochMilli(nowEpoch).toString(),
                new RunSnapshot(childAgent, childRelease, childCaps, childSubAgents), List.of(), null, null, null,
                null, null, null, null, null, null, parentRun.evalRunId(), parentRun.ownerId(), draftRun, null,
                parentRun.id(), parentRun.depth() + 1, List.of());
        store.insertQueued(childRun, nowEpoch);

        var childActive = new ActiveRun(childRun.id(), parentActive.deadlineNanos, parentActive.delegationCount);
        activeRuns.put(childRun.id(), childActive);
        parentActive.children.add(childActive);
        try {
            executeInline(childRun, childActive, List.of(), false);
        } finally {
            parentActive.children.remove(childActive);
            activeRuns.remove(childRun.id(), childActive);
        }

        Run finished = store.require(childRun.id());
        if (!"SUCCEEDED".equals(finished.status())) {
            String err = finished.error() == null || finished.error().isBlank() ? finished.status() : finished.error();
            throw new IllegalStateException("子智能体【" + childAgent.name() + "】执行失败：" + err);
        }
        String output = finished.output() == null ? "" : finished.output().strip();
        if (output.length() > MAX_DELEGATE_OUTPUT_CHARS) {
            output = output.substring(0, MAX_DELEGATE_OUTPUT_CHARS) + "\n\n…（子智能体输出较长已截断）";
        }
        return output;
    }

    private void executeInline(Run queued, ActiveRun active, List<ConversationTurn> history, boolean streamDeltas) {
        if (active.cancelled.get() || active.finalized.get()) {
            activeRuns.remove(queued.id(), active);
            return;
        }
        active.runnerThread = Thread.currentThread();
        long startNanos = System.nanoTime();
        String startedAt = Instant.now().toString();
        var seq = new AtomicInteger(0);
        try {
            store.markRunning(queued.id(), startedAt);
            streams.publishStatus(queued.id(), "RUNNING");
            var snapshot = queued.spec();
            var spec = new RunSpec(workspace.resolve(queued.id()), queued.id(), snapshot.agent().instructions(),
                    snapshot.release().pack(), queued.task(), null, history);
            List<SubAgentSpec> subAgents = snapshot.subAgents() == null ? List.of() : snapshot.subAgents();
            SubAgentInvoker invoker = subAgents.isEmpty()
                    ? null
                    : (childAgentId, subTask, subContext) -> executeSubAgent(queued, active, childAgentId, subTask, subContext);
            var result = runtime.execute(spec, snapshot.tools(), snapshot.agent().builtinTools(),
                    snapshot.agent().modelProfileId(), snapshot.agent().sandboxEnabled(), subAgents, invoker,
                    trace -> {
                        if (active.cancelled.get()) return;
                        try {
                            store.appendEvent(queued.id(), seq.incrementAndGet(), trace);
                        } catch (Exception ex) {
                            LOG.warn("Failed to persist trace event for run {}", queued.id(), ex);
                        }
                        streams.publishTrace(queued.id(), trace);
                    },
                    streamDeltas
                            ? (replyId, delta) -> {
                                if (!active.cancelled.get()) {
                                    streams.publishDelta(queued.id(), replyId, delta);
                                }
                            }
                            : null);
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
            active.runnerThread = null;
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
        final String runId;
        final long createdNanos = System.nanoTime();
        final long deadlineNanos;
        final AtomicInteger delegationCount;
        final Set<ActiveRun> children = ConcurrentHashMap.newKeySet();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        volatile Future<?> future;
        volatile Thread runnerThread;

        private ActiveRun(String runId, long deadlineNanos, AtomicInteger delegationCount) {
            this.runId = runId;
            this.deadlineNanos = deadlineNanos;
            this.delegationCount = delegationCount;
        }
    }

    public record RunSnapshot(Agent agent, Release release, List<Capability> tools, List<SubAgentSpec> subAgents) {
        public RunSnapshot(Agent agent, Release release, List<Capability> tools) {
            this(agent, release, tools, List.of());
        }
    }

    public record RunSummary(String id, String status, String task, String createdAt,
                             String agentId, String agentName, String model,
                             Long durationMs, Integer inputTokens, Integer outputTokens, Integer totalTokens,
                             String evalRunId, String ownerId, Boolean isDraft, Long createdEpochMs,
                             String conversationId, String parentRunId, int depth) {
        public RunSummary(String id, String status, String task, String createdAt,
                          String agentId, String agentName, String model,
                          Long durationMs, Integer inputTokens, Integer outputTokens, Integer totalTokens,
                          String evalRunId, String ownerId, Boolean isDraft, Long createdEpochMs) {
            this(id, status, task, createdAt, agentId, agentName, model,
                    durationMs, inputTokens, outputTokens, totalTokens,
                    evalRunId, ownerId, isDraft, createdEpochMs, null, null, 0);
        }

        public RunSummary(String id, String status, String task, String createdAt,
                          String agentId, String agentName, String model,
                          Long durationMs, Integer inputTokens, Integer outputTokens, Integer totalTokens,
                          String evalRunId, String ownerId, Boolean isDraft, Long createdEpochMs,
                          String conversationId) {
            this(id, status, task, createdAt, agentId, agentName, model,
                    durationMs, inputTokens, outputTokens, totalTokens,
                    evalRunId, ownerId, isDraft, createdEpochMs, conversationId, null, 0);
        }
    }

    public record Run(String id, String status, String task, String createdAt, RunSnapshot spec,
                      List<RunEvent> trace, String model, String output, String error,
                      String startedAt, String finishedAt, Long durationMs,
                      Integer inputTokens, Integer outputTokens, Integer totalTokens,
                      String evalRunId, String ownerId, Boolean isDraft, String conversationId,
                      String parentRunId, int depth, List<RunSummary> childRuns) {
        public Run {
            childRuns = childRuns == null ? List.of() : List.copyOf(childRuns);
        }

        public Run(String id, String status, String task, String createdAt, RunSnapshot spec,
                   List<RunEvent> trace, String model, String output, String error,
                   String startedAt, String finishedAt, Long durationMs,
                   Integer inputTokens, Integer outputTokens, Integer totalTokens,
                   String evalRunId, String ownerId, Boolean isDraft) {
            this(id, status, task, createdAt, spec, trace, model, output, error,
                    startedAt, finishedAt, durationMs, inputTokens, outputTokens, totalTokens,
                    evalRunId, ownerId, isDraft, null, null, 0, List.of());
        }

        public Run(String id, String status, String task, String createdAt, RunSnapshot spec,
                   List<RunEvent> trace, String model, String output, String error,
                   String startedAt, String finishedAt, Long durationMs,
                   Integer inputTokens, Integer outputTokens, Integer totalTokens,
                   String evalRunId, String ownerId, Boolean isDraft, String conversationId) {
            this(id, status, task, createdAt, spec, trace, model, output, error,
                    startedAt, finishedAt, durationMs, inputTokens, outputTokens, totalTokens,
                    evalRunId, ownerId, isDraft, conversationId, null, 0, List.of());
        }
    }
}
