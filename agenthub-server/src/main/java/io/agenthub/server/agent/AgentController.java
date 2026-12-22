package io.agenthub.server.agent;

import io.agenthub.server.security.AccessControl;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class AgentController {
    private final AgentService agents;

    AgentController(AgentService agents) {
        this.agents = agents;
    }

    @PostMapping("/agents")
    @ResponseStatus(HttpStatus.CREATED)
    AgentService.Agent createAgent(@RequestBody AgentRequest request, HttpServletRequest httpRequest) {
        return agents.create(request.name(), request.instructions(), request.releaseId(),
                request.capabilityIds(), request.builtinTools(), request.modelProfileId(),
                request.description(), request.subAgentIds(),
                request.visibility(), request.allowedUserIds(), request.allowedRoles(),
                request.sandboxEnabled(),
                AccessControl.actor(httpRequest));
    }

    /** 修改智能体：标识与归属人不变，其余内容重新校验后覆盖。 */
    @PutMapping("/agents/{id}")
    AgentService.Agent updateAgent(@PathVariable String id, @RequestBody AgentRequest request,
                                   HttpServletRequest httpRequest) {
        return agents.update(id, request.name(), request.instructions(), request.releaseId(),
                request.capabilityIds(), request.builtinTools(), request.modelProfileId(),
                request.description(), request.subAgentIds(),
                request.visibility(), request.allowedUserIds(), request.allowedRoles(),
                request.sandboxEnabled(),
                AccessControl.actor(httpRequest));
    }

    @DeleteMapping("/agents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteAgent(@PathVariable String id, HttpServletRequest httpRequest) {
        agents.delete(id, AccessControl.actor(httpRequest));
    }

    record AgentRequest(String name, String instructions, String releaseId,
                        List<String> capabilityIds, List<String> builtinTools, String modelProfileId,
                        String description, List<String> subAgentIds,
                        String visibility, List<String> allowedUserIds, List<String> allowedRoles,
                        Boolean sandboxEnabled) {}
}
