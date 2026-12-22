package io.agenthub.server.execution;

import io.agenthub.server.security.AccessControl;
import io.agenthub.server.security.AccessControl.Actor;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/conversations")
class ConversationController {
    private final ConversationService conversations;

    ConversationController(ConversationService conversations) {
        this.conversations = conversations;
    }

    @GetMapping
    List<ConversationService.ConversationSummary> list(@RequestParam(required = false) String agentId,
                                                       HttpServletRequest request) {
        return conversations.list(ownerFilter(request), agentId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ConversationService.ConversationSummary create(@RequestBody CreateRequest body,
                                                   HttpServletRequest request) {
        return conversations.create(body.agentId(), body.title(), AccessControl.actor(request));
    }

    @GetMapping("/{id}")
    ConversationService.ConversationDetail detail(@PathVariable String id, HttpServletRequest request) {
        return conversations.detail(id, ownerFilter(request));
    }

    @PatchMapping("/{id}")
    ConversationService.ConversationSummary rename(@PathVariable String id, @RequestBody RenameRequest body,
                                                   HttpServletRequest request) {
        return conversations.rename(id, body.title(), ownerFilter(request));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String id, HttpServletRequest request) {
        conversations.delete(id, ownerFilter(request));
    }

    @PostMapping("/{id}/messages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ExecutionService.Run sendMessage(@PathVariable String id, @RequestBody MessageRequest body,
                                     HttpServletRequest request) {
        return conversations.sendMessage(id, body.message(), AccessControl.actor(request));
    }

    private static String ownerFilter(HttpServletRequest request) {
        Actor actor = AccessControl.actor(request);
        return actor.authEnabled() ? actor.userId() : null;
    }

    record CreateRequest(String agentId, String title) {}

    record RenameRequest(String title) {}

    record MessageRequest(String message) {}
}
