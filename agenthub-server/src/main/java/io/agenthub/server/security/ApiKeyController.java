package io.agenthub.server.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/api-keys")
class ApiKeyController {
    private final ApiKeyService apiKeys;

    ApiKeyController(ApiKeyService apiKeys) {
        this.apiKeys = apiKeys;
    }

    @GetMapping
    List<ApiKeyService.ApiKeySummary> list(HttpServletRequest request) {
        return apiKeys.list(AccessControl.actor(request));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApiKeyService.ApiKeyCreated create(@RequestBody CreateKeyRequest body, HttpServletRequest request) {
        return apiKeys.create(body.name(), body.allowedAgentIds(), body.expiresInDays(), AccessControl.actor(request));
    }

    @PutMapping("/{id}")
    ApiKeyService.ApiKeySummary update(@PathVariable String id, @RequestBody UpdateKeyRequest body,
                                       HttpServletRequest request) {
        return apiKeys.update(id, body.name(), body.allowedAgentIds(), body.enabled(), AccessControl.actor(request));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String id, HttpServletRequest request) {
        apiKeys.delete(id, AccessControl.actor(request));
    }

    record CreateKeyRequest(String name, List<String> allowedAgentIds, Integer expiresInDays) {}

    record UpdateKeyRequest(String name, List<String> allowedAgentIds, Boolean enabled) {}
}
