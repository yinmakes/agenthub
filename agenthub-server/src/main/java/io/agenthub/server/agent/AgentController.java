package io.agenthub.server.agent;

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
    AgentService.Agent createAgent(@RequestBody AgentRequest request) {
        return agents.create(request.name(), request.instructions(), request.releaseId(), request.capabilityIds());
    }

    record AgentRequest(String name, String instructions, String releaseId, List<String> capabilityIds) {}
}
