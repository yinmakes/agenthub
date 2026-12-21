package io.agenthub.server.eval;

import io.agenthub.server.security.AuthFilter;
import io.agenthub.server.security.AuthService;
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
    List<EvalService.EvalSuite> listSuites() {
        return evals.listSuites();
    }

    @GetMapping("/evals/{id}")
    EvalService.EvalSuite getSuite(@PathVariable String id) {
        return evals.requireSuite(id);
    }

    @PostMapping("/evals")
    @ResponseStatus(HttpStatus.CREATED)
    EvalService.EvalSuite create(@RequestBody SuiteRequest request) {
        return evals.createSuite(request.name(), request.description(), request.agentId(), request.cases());
    }

    @PutMapping("/evals/{id}")
    EvalService.EvalSuite update(@PathVariable String id, @RequestBody SuiteRequest request) {
        return evals.updateSuite(id, request.name(), request.description(), request.agentId(), request.cases());
    }

    @DeleteMapping("/evals/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String id) {
        evals.deleteSuite(id);
    }

    @PostMapping("/evals/{id}/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    EvalService.EvalRunSummary start(@PathVariable String id, @RequestBody(required = false) RunEvalRequest request,
                                     HttpServletRequest httpRequest) {
        String agentId = request == null ? null : request.agentId();
        String draftName = request == null ? null : request.draftName();
        var user = (AuthService.UserInfo) httpRequest.getAttribute(AuthFilter.USER_ATTR);
        return evals.startRun(id, agentId, draftName, user == null ? null : user.id());
    }

    @GetMapping("/eval-runs")
    List<EvalService.EvalRunSummary> listRuns(@RequestParam(required = false) String suiteId) {
        return evals.listRuns(suiteId);
    }

    @GetMapping("/eval-runs/{id}")
    EvalService.EvalRunDetail getRun(@PathVariable String id) {
        return evals.requireRun(id);
    }

    @GetMapping("/eval-runs/{id}/compare")
    EvalService.EvalComparison compare(@PathVariable String id, @RequestParam String baseId) {
        return evals.compare(id, baseId);
    }

    record SuiteRequest(String name, String description, String agentId, List<EvalService.EvalCase> cases) {}
    record RunEvalRequest(String agentId, String draftName) {}
}
