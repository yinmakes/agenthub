package io.agenthub.server.execution;


import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class ExecutionController {
    private final ExecutionService execution;

    ExecutionController(ExecutionService execution) {
        this.execution = execution;
    }

    @GetMapping("/runs/{id}")
    ExecutionService.Run run(@PathVariable String id) {
        return execution.find(id);
    }

    @PostMapping("/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ExecutionService.Run start(@RequestBody RunRequest request) {
        return execution.enqueue(request.agentId(), request.task(), request.draftName());
    }

    record RunRequest(String agentId, String task, String draftName) {}
}
