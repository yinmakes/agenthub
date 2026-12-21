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
        return agents.create(request.name(), request.instructions(), request.releaseId(),
                request.capabilityIds(), request.builtinTools(), request.modelProfileId(),
                request.description(), request.subAgentIds());
    }

    /** 修改智能体：标识不变，其余内容重新校验后覆盖。 */
    @PutMapping("/agents/{id}")
    AgentService.Agent updateAgent(@PathVariable String id, @RequestBody AgentRequest request) {
        return agents.update(id, request.name(), request.instructions(), request.releaseId(),
                request.capabilityIds(), request.builtinTools(), request.modelProfileId(),
                request.description(), request.subAgentIds());
    }

    @DeleteMapping("/agents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteAgent(@PathVariable String id) {
        agents.delete(id);
    }

    record AgentRequest(String name, String instructions, String releaseId,
                        List<String> capabilityIds, List<String> builtinTools, String modelProfileId,
                        String description, List<String> subAgentIds) {}
}
