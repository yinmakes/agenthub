package io.agenthub.server.execution;


import io.agenthub.server.security.AccessControl;
import io.agenthub.server.security.AccessControl.Actor;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
class ExecutionController {
    private final ExecutionService execution;

    ExecutionController(ExecutionService execution) {
        this.execution = execution;
    }

    @GetMapping("/runs")
    List<ExecutionService.RunSummary> list(@RequestParam(required = false) String status,
                                           @RequestParam(required = false) String agentId,
                                           @RequestParam(required = false) String q,
                                           @RequestParam(defaultValue = "25") int limit,
                                           @RequestParam(required = false) Long before,
                                           HttpServletRequest httpRequest) {
        return execution.list(status, agentId, q, limit, before, ownerFilter(httpRequest));
    }

    @GetMapping("/runs/{id}")
    ExecutionService.Run run(@PathVariable String id, HttpServletRequest httpRequest) {
        return execution.findForUser(id, ownerFilter(httpRequest));
    }

    @GetMapping(path = "/runs/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(@PathVariable String id, HttpServletRequest httpRequest) {
        return execution.stream(id, ownerFilter(httpRequest));
    }

    @PostMapping("/runs/{id}/cancel")
    ExecutionService.Run cancel(@PathVariable String id, HttpServletRequest httpRequest) {
        return execution.cancel(id, ownerFilter(httpRequest));
    }

    @PostMapping("/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ExecutionService.Run start(@RequestBody RunRequest request, HttpServletRequest httpRequest) {
        return execution.enqueueForActor(request.agentId(), request.task(), request.draftName(),
                AccessControl.actor(httpRequest));
    }

    private static String ownerFilter(HttpServletRequest httpRequest) {
        Actor actor = AccessControl.actor(httpRequest);
        return actor.isAdmin() ? null : actor.userId();
    }

    record RunRequest(String agentId, String task, String draftName) {}
}
