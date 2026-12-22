package io.agenthub.server.eval;

import io.agenthub.server.security.AccessControl;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class EvalController {
    private final EvalService evals;

    EvalController(EvalService evals) {
        this.evals = evals;
    }

    @GetMapping("/evals")
    List<EvalService.EvalSuite> listSuites(HttpServletRequest httpRequest) {
        return evals.listSuites(AccessControl.actor(httpRequest));
    }

    @GetMapping("/evals/{id}")
    EvalService.EvalSuite getSuite(@PathVariable String id, HttpServletRequest httpRequest) {
        return evals.requireSuite(id, AccessControl.actor(httpRequest));
    }

    @PostMapping("/evals")
    @ResponseStatus(HttpStatus.CREATED)
    EvalService.EvalSuite create(@RequestBody SuiteRequest request, HttpServletRequest httpRequest) {
        return evals.createSuite(request.name(), request.description(), request.agentId(), request.cases(),
                AccessControl.actor(httpRequest));
    }

    @PutMapping("/evals/{id}")
    EvalService.EvalSuite update(@PathVariable String id, @RequestBody SuiteRequest request,
                                 HttpServletRequest httpRequest) {
        return evals.updateSuite(id, request.name(), request.description(), request.agentId(), request.cases(),
                AccessControl.actor(httpRequest));
    }

    @DeleteMapping("/evals/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String id, HttpServletRequest httpRequest) {
        evals.deleteSuite(id, AccessControl.actor(httpRequest));
    }

    @PostMapping("/evals/{id}/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    EvalService.EvalRunSummary start(@PathVariable String id, @RequestBody(required = false) RunEvalRequest request,
                                     HttpServletRequest httpRequest) {
        String agentId = request == null ? null : request.agentId();
        String draftName = request == null ? null : request.draftName();
        return evals.startRun(id, agentId, draftName, AccessControl.actor(httpRequest));
    }

    @GetMapping("/eval-runs")
    List<EvalService.EvalRunSummary> listRuns(@RequestParam(required = false) String suiteId,
                                              HttpServletRequest httpRequest) {
        return evals.listRuns(suiteId, AccessControl.actor(httpRequest));
    }

    @GetMapping("/eval-runs/{id}")
    EvalService.EvalRunDetail getRun(@PathVariable String id, HttpServletRequest httpRequest) {
        return evals.requireRun(id, AccessControl.actor(httpRequest));
    }

    @GetMapping("/eval-runs/{id}/compare")
    EvalService.EvalComparison compare(@PathVariable String id, @RequestParam String baseId,
                                       HttpServletRequest httpRequest) {
        return evals.compare(id, baseId, AccessControl.actor(httpRequest));
    }

    record SuiteRequest(String name, String description, String agentId, List<EvalService.EvalCase> cases) {}
    record RunEvalRequest(String agentId, String draftName) {}
}
