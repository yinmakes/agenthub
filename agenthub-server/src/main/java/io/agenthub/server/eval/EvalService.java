package io.agenthub.server.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.execution.ExecutionService;
import io.agenthub.server.execution.ExecutionService.Run;
import io.agenthub.server.security.AccessControl.Actor;
import io.agenthub.server.skill.SkillService;
import io.agenthub.server.storage.Catalog;
import jakarta.annotation.PreDestroy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class EvalService implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(EvalService.class);
    private static final int MAX_CASES = 50;
    public static final Catalog.Kind<EvalSuite> SUITES = new Catalog.Kind<>("eval_suite", EvalSuite.class);

    private final Catalog catalog;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AgentService agents;
    private final SkillService skills;
    private final ExecutionService execution;
    private final ExecutorService runner = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "agenthub-eval-1");
        t.setDaemon(true);
        return t;
    });

    EvalService(Catalog catalog, JdbcTemplate jdbc, ObjectMapper json,
                AgentService agents, SkillService skills, ExecutionService execution) {
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.json = json;
        this.agents = agents;
        this.skills = skills;
        this.execution = execution;
    }

    @Override
    public void run(ApplicationArguments args) {
        int interrupted = jdbc.update(
                "UPDATE eval_runs SET status = 'INTERRUPTED', finished_at = ? WHERE status IN ('QUEUED', 'RUNNING')",
                Instant.now().toString());
        if (interrupted > 0) LOG.info("Marked {} interrupted eval runs after restart", interrupted);
    }

    @PreDestroy
    void shutdown() {
        runner.shutdownNow();
    }

    public List<EvalSuite> listSuites() {
        return listSuites(Actor.local());
    }

    public List<EvalSuite> listSuites(Actor actor) {
        return catalog.list(SUITES).stream()
                .filter(suite -> canAccessAgentId(suite.agentId(), actor))
                .toList();
    }

    public EvalSuite requireSuite(String id) {
        return catalog.require(SUITES, id);
    }

    public EvalSuite requireSuite(String id, Actor actor) {
        var suite = catalog.require(SUITES, id);
        if (!actor.isAdmin()) {
            agents.requireUsable(suite.agentId(), actor);
        }
        return suite;
    }

    public EvalSuite createSuite(String name, String description, String agentId, List<EvalCase> cases, Actor actor) {
        var suite = normalize(UUID.randomUUID().toString(), name, description, agentId, cases, actor);
        catalog.insert(SUITES, suite.id(), suite);
        return suite;
    }

    public EvalSuite updateSuite(String id, String name, String description, String agentId,
                                 List<EvalCase> cases, Actor actor) {
        requireSuite(id, actor);
        var suite = normalize(id, name, description, agentId, cases, actor);
        catalog.update(SUITES, id, suite);
        return suite;
    }

    public void deleteSuite(String id, Actor actor) {
        requireSuite(id, actor);
        catalog.delete(SUITES, id);
    }

    public EvalRunSummary startRun(String suiteId, String overrideAgentId, String draftName, Actor actor) {
        var suite = requireSuite(suiteId, actor);
        String agentId = (overrideAgentId == null || overrideAgentId.isBlank()) ? suite.agentId() : overrideAgentId.strip();
        var agent = agents.requireUsable(agentId, actor);
        boolean isDraft = draftName != null && !draftName.isBlank();
        String skillName;
        String releaseId;
        if (isDraft) {
            var draft = skills.requireReadableDraft(draftName.strip(), actor);
            skillName = draft.name();
            releaseId = null;
        } else {
            var release = skills.requireRelease(agent.releaseId());
            skillName = release.name();
            releaseId = release.id();
        }
        String createdBy = actor.authEnabled() ? actor.userId() : null;
        String evalRunId = UUID.randomUUID().toString();
        long nowEpoch = System.currentTimeMillis();
        String createdAt = Instant.ofEpochMilli(nowEpoch).toString();
        jdbc.update("""
                        INSERT INTO eval_runs (
                            id, suite_id, suite_name, agent_id, agent_name, skill_name, release_id,
                            draft_name, model, status, total_cases, pass_count, fail_count,
                            created_by, created_at, created_epoch_ms
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'QUEUED', ?, 0, 0, ?, ?, ?)
                        """,
                evalRunId, suite.id(), suite.name(), agent.id(), agent.name(), skillName, releaseId,
                isDraft ? draftName.strip() : null, null, suite.cases().size(),
                createdBy, createdAt, nowEpoch);
        for (int i = 0; i < suite.cases().size(); i++) {
            var testCase = suite.cases().get(i);
            jdbc.update("""
                            INSERT INTO eval_case_results (
                                eval_run_id, case_index, case_id, case_name, task, status
                            ) VALUES (?, ?, ?, ?, ?, 'PENDING')
                            """,
                    evalRunId, i, testCase.id(), testCase.name(), testCase.task());
        }
        List<EvalCase> snapshotCases = List.copyOf(suite.cases());
        String draftParam = isDraft ? draftName.strip() : null;
        runner.submit(() -> executeSuite(evalRunId, agent.id(), draftParam, snapshotCases, createdBy));
        return requireRunSummary(evalRunId);
    }

    private void executeSuite(String evalRunId, String agentId, String draftName, List<EvalCase> cases, String createdBy) {
        jdbc.update("UPDATE eval_runs SET status = 'RUNNING' WHERE id = ?", evalRunId);
        int passCount = 0;
        int failCount = 0;
        long durationSum = 0L;
        boolean hasDuration = false;
        int tokenSum = 0;
        boolean hasTokens = false;
        String lastModel = null;
        try {
            for (int i = 0; i < cases.size(); i++) {
                if (Thread.currentThread().isInterrupted()) {
                    jdbc.update("UPDATE eval_runs SET status = 'INTERRUPTED', finished_at = ? WHERE id = ?",
                            Instant.now().toString(), evalRunId);
                    return;
                }
                var testCase = cases.get(i);
                jdbc.update("UPDATE eval_case_results SET status = 'RUNNING' WHERE eval_run_id = ? AND case_index = ?",
                        evalRunId, i);
                try {
                    Run queued = enqueueWithBackoff(agentId, testCase.task(), draftName, evalRunId, createdBy);
                    jdbc.update("UPDATE eval_case_results SET run_id = ? WHERE eval_run_id = ? AND case_index = ?",
                            queued.id(), evalRunId, i);
                    Run completed = awaitRun(queued.id());
                    if (completed.model() != null && !completed.model().isBlank()) lastModel = completed.model();
                    var evaluation = EvalEvaluator.evaluate(testCase.assertions(), completed);
                    if (evaluation.passed()) passCount++;
                    else failCount++;
                    if (completed.durationMs() != null) {
                        durationSum += completed.durationMs();
                        hasDuration = true;
                    }
                    if (completed.totalTokens() != null) {
                        tokenSum += completed.totalTokens();
                        hasTokens = true;
                    }
                    jdbc.update("""
                                    UPDATE eval_case_results
                                    SET status = 'COMPLETED', passed = ?, failures_json = ?,
                                        duration_ms = ?, total_tokens = ?
                                    WHERE eval_run_id = ? AND case_index = ?
                                    """,
                            evaluation.passed(), writeJson(evaluation.failures()),
                            completed.durationMs(), completed.totalTokens(), evalRunId, i);
                } catch (Exception e) {
                    failCount++;
                    jdbc.update("""
                                    UPDATE eval_case_results
                                    SET status = 'COMPLETED', passed = ?, failures_json = ?
                                    WHERE eval_run_id = ? AND case_index = ?
                                    """,
                            false, writeJson(List.of("执行异常：" + safeMessage(e))), evalRunId, i);
                }
            }
            jdbc.update("""
                            UPDATE eval_runs
                            SET status = 'COMPLETED', model = ?, pass_count = ?, fail_count = ?,
                                total_duration_ms = ?, total_tokens = ?, finished_at = ?
                            WHERE id = ?
                            """,
                    lastModel, passCount, failCount,
                    hasDuration ? durationSum : null,
                    hasTokens ? tokenSum : null,
                    Instant.now().toString(), evalRunId);
        } catch (Exception e) {
            LOG.warn("Eval run {} failed unexpectedly", evalRunId, e);
            jdbc.update("UPDATE eval_runs SET status = 'FAILED', finished_at = ? WHERE id = ?",
                    Instant.now().toString(), evalRunId);
        }
    }

    private Run enqueueWithBackoff(String agentId, String task, String draftName, String evalRunId, String createdBy)
            throws InterruptedException {
        for (int attempt = 0; ; attempt++) {
            try {
                return execution.enqueue(agentId, task, draftName, evalRunId, createdBy);
            } catch (ResponseStatusException e) {
                if (e.getStatusCode() != HttpStatus.TOO_MANY_REQUESTS || attempt >= 3) {
                    throw e;
                }
                Thread.sleep(1000L);
            }
        }
    }

    private Run awaitRun(String runId) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(4).toNanos();
        while (System.nanoTime() < deadline) {
            Run current = execution.find(runId);
            if (!"QUEUED".equals(current.status()) && !"RUNNING".equals(current.status())) {
                return current;
            }
            Thread.sleep(150);
        }
        throw new IllegalStateException("用例执行超时");
    }

    public List<EvalRunSummary> listRuns(String suiteId, Actor actor) {
        List<EvalRunSummary> runs = (suiteId == null || suiteId.isBlank())
                ? jdbc.query("SELECT * FROM eval_runs ORDER BY created_epoch_ms DESC, id DESC LIMIT 50", this::mapRunSummary)
                : jdbc.query("SELECT * FROM eval_runs WHERE suite_id = ? ORDER BY created_epoch_ms DESC, id DESC LIMIT 50",
                        this::mapRunSummary, suiteId.strip());
        if (actor.isAdmin()) return runs;
        return runs.stream().filter(run -> canAccessRun(run, actor)).toList();
    }

    public EvalRunDetail requireRun(String id, Actor actor) {
        EvalRunSummary summary = requireRunSummary(id);
        if (!canAccessRun(summary, actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看该评测报告");
        }
        List<EvalCaseResult> results = jdbc.query(
                "SELECT * FROM eval_case_results WHERE eval_run_id = ? ORDER BY case_index ASC",
                this::mapCaseResult, id);
        return new EvalRunDetail(summary, results);
    }

    public EvalComparison compare(String targetId, String baseId, Actor actor) {
        EvalRunDetail target = requireRun(targetId, actor);
        EvalRunDetail base = requireRun(baseId, actor);
        Map<String, EvalCaseResult> baseByCase = new HashMap<>();
        for (EvalCaseResult result : base.results()) baseByCase.put(result.caseId(), result);
        int regressed = 0, fixed = 0;
        var diffs = new ArrayList<CaseDiff>();
        for (EvalCaseResult current : target.results()) {
            EvalCaseResult previous = baseByCase.get(current.caseId());
            String change;
            if (previous == null || previous.passed() == null || current.passed() == null) {
                change = "NEW";
            } else if (previous.passed() && !current.passed()) {
                change = "REGRESSED";
                regressed++;
            } else if (!previous.passed() && current.passed()) {
                change = "FIXED";
                fixed++;
            } else {
                change = current.passed() ? "STILL_PASS" : "STILL_FAIL";
            }
            Long durationDelta = current.durationMs() != null && previous != null && previous.durationMs() != null
                    ? current.durationMs() - previous.durationMs() : null;
            Integer tokenDelta = current.totalTokens() != null && previous != null && previous.totalTokens() != null
                    ? current.totalTokens() - previous.totalTokens() : null;
            diffs.add(new CaseDiff(current.caseId(), current.caseName(), change,
                    previous == null ? null : previous.passed(), current.passed(), durationDelta, tokenDelta,
                    current.failures(), current.runId()));
        }
        return new EvalComparison(target.run(), base.run(),
                target.run().passCount() - base.run().passCount(), regressed, fixed, diffs);
    }

    private EvalRunSummary requireRunSummary(String id) {
        if (id == null || id.isBlank() || id.length() > 120) {
            throw new IllegalArgumentException("缺少有效的评测运行标识");
        }
        return jdbc.query("SELECT * FROM eval_runs WHERE id = ?", this::mapRunSummary, id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "评测运行记录不存在"));
    }

    private boolean canAccessAgentId(String agentId, Actor actor) {
        if (actor.isAdmin()) return true;
        try {
            return agents.canUse(agents.require(agentId), actor);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean canAccessRun(EvalRunSummary run, Actor actor) {
        return actor.isAdmin() || actor.owns(run.createdBy()) || canAccessAgentId(run.agentId(), actor);
    }

    private EvalSuite normalize(String id, String name, String description, String agentId,
                                List<EvalCase> cases, Actor actor) {
        if (name == null || name.isBlank() || name.length() > 100) {
            throw new IllegalArgumentException("评测集名称须为 1 至 100 字符");
        }
        if (description != null && description.length() > 500) {
            throw new IllegalArgumentException("评测集描述最多 500 字符");
        }
        agents.requireUsable(agentId, actor);
        if (cases == null || cases.isEmpty() || cases.size() > MAX_CASES) {
            throw new IllegalArgumentException("评测集须包含 1 至 " + MAX_CASES + " 条用例");
        }
        var normalized = new ArrayList<EvalCase>();
        for (int i = 0; i < cases.size(); i++) {
            var item = cases.get(i);
            if (item == null || item.task() == null || item.task().isBlank() || item.task().length() > 4000) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条用例任务须为 1 至 4000 字符");
            }
            String caseId = item.id() == null || item.id().isBlank() ? UUID.randomUUID().toString().substring(0, 8) : item.id().strip();
            String caseName = item.name() == null || item.name().isBlank() ? "用例 " + (i + 1) : item.name().strip();
            if (caseName.length() > 120) throw new IllegalArgumentException("用例名称最多 120 字符");
            var a = item.assertions() == null ? new Assertions(List.of(), List.of(), List.of(), List.of(), true, null, null) : item.assertions();
            var cleanedAssertions = new Assertions(cleanList(a.mustCallTools()), cleanList(a.forbidTools()),
                    cleanList(a.outputContains()), cleanList(a.outputNotContains()),
                    a.expectComplete() == null ? Boolean.TRUE : a.expectComplete(),
                    a.maxDurationMs(), a.maxTotalTokens());
            normalized.add(new EvalCase(caseId, caseName, item.task().strip(), cleanedAssertions));
        }
        return new EvalSuite(id, name.strip(), description == null ? "" : description.strip(), agentId, List.copyOf(normalized));
    }

    private static List<String> cleanList(List<String> input) {
        if (input == null || input.isEmpty()) return List.of();
        return input.stream().filter(s -> s != null && !s.isBlank()).map(String::strip).distinct().toList();
    }

    private EvalRunSummary mapRunSummary(ResultSet rs, int row) throws SQLException {
        return new EvalRunSummary(
                rs.getString("id"), rs.getString("suite_id"), rs.getString("suite_name"),
                rs.getString("agent_id"), rs.getString("agent_name"),
                rs.getString("skill_name"), rs.getString("release_id"), rs.getString("draft_name"),
                rs.getString("model"), rs.getString("status"),
                rs.getInt("total_cases"), rs.getInt("pass_count"), rs.getInt("fail_count"),
                nullableLong(rs, "total_duration_ms"), nullableInt(rs, "total_tokens"),
                rs.getString("created_by"), rs.getString("created_at"), rs.getString("finished_at"));
    }

    private EvalCaseResult mapCaseResult(ResultSet rs, int row) throws SQLException {
        boolean passedRaw = rs.getBoolean("passed");
        Boolean passed = rs.wasNull() ? null : passedRaw;
        return new EvalCaseResult(
                rs.getString("case_id"), rs.getString("case_name"), rs.getString("task"),
                rs.getString("run_id"), rs.getString("status"), passed,
                readFailures(rs.getString("failures_json")),
                nullableLong(rs, "duration_ms"), nullableInt(rs, "total_tokens"));
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long value = rs.getLong(col);
        return rs.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rs, String col) throws SQLException {
        int value = rs.getInt(col);
        return rs.wasNull() ? null : value;
    }

    private static String safeMessage(Exception e) {
        String msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg.substring(0, Math.min(200, msg.length()));
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("无法序列化评测数据", e);
        }
    }

    private List<String> readFailures(String text) {
        if (text == null || text.isBlank()) return List.of();
        try {
            return json.readValue(text, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    public record Assertions(List<String> mustCallTools, List<String> forbidTools,
                             List<String> outputContains, List<String> outputNotContains,
                             Boolean expectComplete, Long maxDurationMs, Integer maxTotalTokens) {}

    public record EvalCase(String id, String name, String task, Assertions assertions) {}

    public record EvalSuite(String id, String name, String description, String agentId, List<EvalCase> cases) {}

    public record EvalRunSummary(String id, String suiteId, String suiteName, String agentId, String agentName,
                                 String skillName, String releaseId, String draftName, String model, String status,
                                 int totalCases, int passCount, int failCount,
                                 Long totalDurationMs, Integer totalTokens,
                                 String createdBy, String createdAt, String finishedAt) {}

    public record EvalCaseResult(String caseId, String caseName, String task, String runId, String status,
                                 Boolean passed, List<String> failures, Long durationMs, Integer totalTokens) {}

    public record EvalRunDetail(EvalRunSummary run, List<EvalCaseResult> results) {}

    public record CaseDiff(String caseId, String caseName, String change, Boolean basePassed, Boolean targetPassed,
                           Long durationDeltaMs, Integer tokenDelta, List<String> failures, String runId) {}

    public record EvalComparison(EvalRunSummary target, EvalRunSummary base,
                                 int passDelta, int regressed, int fixed, List<CaseDiff> cases) {}
}
