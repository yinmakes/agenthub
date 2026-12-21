package io.agenthub.server.execution;


import io.agenthub.server.security.AuthFilter;
import io.agenthub.server.security.AuthService;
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
        return execution.list(status, agentId, q, limit, before, viewerOwnerId(httpRequest));
    }

    @GetMapping("/runs/{id}")
    ExecutionService.Run run(@PathVariable String id, HttpServletRequest httpRequest) {
        return execution.findForUser(id, viewerOwnerId(httpRequest));
    }

    @GetMapping(path = "/runs/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(@PathVariable String id, HttpServletRequest httpRequest) {
        return execution.stream(id, viewerOwnerId(httpRequest));
    }

    @PostMapping("/runs/{id}/cancel")
    ExecutionService.Run cancel(@PathVariable String id, HttpServletRequest httpRequest) {
        return execution.cancel(id, viewerOwnerId(httpRequest));
    }

    @PostMapping("/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ExecutionService.Run start(@RequestBody RunRequest request, HttpServletRequest httpRequest) {
        var user = (AuthService.UserInfo) httpRequest.getAttribute(AuthFilter.USER_ATTR);
        return execution.enqueue(request.agentId(), request.task(), request.draftName(), null, user == null ? null : user.id());
    }

    private static String viewerOwnerId(HttpServletRequest httpRequest) {
        var user = (AuthService.UserInfo) httpRequest.getAttribute(AuthFilter.USER_ATTR);
        return user != null && "VIEWER".equals(user.role()) ? user.id() : null;
    }

    record RunRequest(String agentId, String task, String draftName) {}
}
