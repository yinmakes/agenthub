package io.agenthub.server.execution;

import io.agenthub.runtime.api.RunEvent;
import io.agenthub.runtime.api.RunSpec;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.server.agent.AgentService.Agent;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.ToolAssembler;
import io.agenthub.server.skill.SkillService.Release;
import io.agenthub.server.skill.SkillService;
import io.agenthub.server.storage.Catalog;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ExecutionService implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionService.class);
    private static final Catalog.Kind<Run> RUNS = new Catalog.Kind<>("run", Run.class);

    private final Catalog catalog;
    private final AgentService agents;
    private final SkillService skills;
    private final CapabilityService capabilities;
    private final ToolAssembler tools;
    private final ThreadPoolTaskExecutor executor;
    private final RunExecutor runtime;
    private final Path workspace;

    ExecutionService(Catalog catalog, AgentService agents, SkillService skills, CapabilityService capabilities,
                     ToolAssembler tools, ThreadPoolTaskExecutor executor, RunExecutor runtime,
                     @Value("${agenthub.workspace}") String workDir) {
        this.catalog = catalog;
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
        for (Run run : catalog.list(RUNS)) {
            if (List.of("QUEUED", "RUNNING").contains(run.status())) {
                catalog.update(RUNS, run.id(), run.status("INTERRUPTED", null, null, "服务重启时运行中断，可重新发起"));
            }
        }
    }

    public List<RunSummary> recent() {
        return catalog.recent(RUNS).stream()
                .map(run -> new RunSummary(run.id(), run.status(), run.task(), run.createdAt(),
                        run.spec().agent().id(), run.spec().agent().name(), run.model())).toList();
    }

    public Run find(String id) {
        return catalog.require(RUNS, id);
    }

    Run enqueue(String agentId, String task, String draftName) {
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
        List<Capability> tools = agent.capabilityIds().stream()
                .map(capabilities::require)
                .filter(capability -> RunPolicy.allowsSource(draftRun, capability.source())).toList();
        this.tools.check(tools, release.pack());
        var run = new Run(UUID.randomUUID().toString(), "QUEUED", task, Instant.now().toString(),
                new RunSnapshot(agent, release, tools), List.of(), null, null, null);
        catalog.insert(RUNS, run.id(), run);
        try {
            executor.execute(() -> execute(run));
        } catch (RejectedExecutionException e) {
            catalog.update(RUNS, run.id(), run.status("FAILED", null, null, "运行队列已满，请稍后重试"));
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "运行队列已满，请稍后重试");
        }
        return run;
    }

    private void execute(Run queued) {
        var running = new java.util.concurrent.atomic.AtomicReference<>(queued.status("RUNNING", null, null, null));
        try {
            catalog.update(RUNS, queued.id(), running.get());
            var snapshot = queued.spec();
            var spec = new RunSpec(workspace.resolve(queued.id()), queued.id(), snapshot.agent().instructions(),
                    snapshot.release().pack(), queued.task());
            var result = runtime.execute(spec, snapshot.tools(), trace -> {
                var progress = running.updateAndGet(run -> run.withTrace(trace));
                catalog.update(RUNS, progress.id(), progress);
            });
            catalog.update(RUNS, queued.id(), running.get().status(result.complete() ? "SUCCEEDED" : "FAILED",
                    result.model(), result.output(), result.complete() ? null : "运行中有工具未成功"));
        } catch (Exception e) {
            LOG.warn("Agent run {} failed", queued.id(), e);
            catalog.update(RUNS, queued.id(), running.get().status("FAILED", null, null, "执行失败：" + rootMessage(e)));
        }
    }

    private static String rootMessage(Exception e) {
        Throwable cause = e;
        while (cause.getCause() != null) cause = cause.getCause();
        String message = cause.getMessage();
        if (message == null || message.isBlank()) message = cause.getClass().getSimpleName();
        message = message.replaceAll("\\s+", " ").strip();
        return message.substring(0, Math.min(200, message.length()));
    }

    public record RunSnapshot(Agent agent, Release release, List<Capability> tools) {}
    public record RunSummary(String id, String status, String task, String createdAt,
                             String agentId, String agentName, String model) {}
    public record Run(String id, String status, String task, String createdAt, RunSnapshot spec,
               List<RunEvent> trace, String model, String output, String error) {
        Run status(String next, String model, String output, String error) {
            return new Run(id, next, task, createdAt, spec, trace, model, output, error);
        }

        Run withTrace(RunEvent event) {
            var next = new java.util.ArrayList<>(trace);
            next.add(event);
            return new Run(id, status, task, createdAt, spec, List.copyOf(next), model, output, error);
        }
    }
}
