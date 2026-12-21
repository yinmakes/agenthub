package io.agenthub.server.config;

import io.agenthub.server.agent.AgentService;
import io.agenthub.server.agent.AgentService.Agent;
import io.agenthub.server.config.ModelSettingsService.ModelProfile;
import io.agenthub.server.execution.ExecutionService;
import io.agenthub.server.execution.ExecutionService.RunSummary;
import io.agenthub.server.plugin.BuiltinToolCatalog;
import io.agenthub.server.plugin.BuiltinToolCatalog.BuiltinToolGroup;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.security.AuthFilter;
import io.agenthub.server.security.AuthService;
import io.agenthub.server.skill.SkillService;
import io.agenthub.server.skill.SkillService.DraftSummary;
import io.agenthub.server.skill.SkillService.ReleaseSummary;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class StudioController {
    private final ModelSettingsService modelSettings;
    private final CapabilityService capabilities;
    private final BuiltinToolCatalog builtinTools;
    private final SkillService skills;
    private final AgentService agents;
    private final ExecutionService execution;

    StudioController(ModelSettingsService modelSettings, CapabilityService capabilities,
                     BuiltinToolCatalog builtinTools, SkillService skills,
                     AgentService agents, ExecutionService execution) {
        this.modelSettings = modelSettings;
        this.capabilities = capabilities;
        this.builtinTools = builtinTools;
        this.skills = skills;
        this.agents = agents;
        this.execution = execution;
    }

    @GetMapping("/health")
    Map<String, String> health() {
        return Map.of("status", "UP");
    }

    @GetMapping("/studio")
    Overview overview(HttpServletRequest request) {
        var status = modelSettings.status();
        var user = (AuthService.UserInfo) request.getAttribute(AuthFilter.USER_ATTR);
        var runs = user != null && "VIEWER".equals(user.role())
                ? execution.recentForOwner(user.id())
                : execution.recent();
        return new Overview(status.mode(), status.modelName(), status.activeLabel(), status.overridden(),
                capabilities.configuredSources(), status.profiles(), builtinTools.list(), capabilities.list(),
                skills.draftSummaries(), skills.releases(), agents.list(), runs);
    }

    record Overview(String mode, String model, String modelLabel, boolean modelOverridden,
                    Map<String, Boolean> externalSources, List<ModelProfile> modelProfiles,
                    List<BuiltinToolGroup> builtinTools, List<Capability> capabilities,
                    List<DraftSummary> drafts, List<ReleaseSummary> releases,
                    List<Agent> agents, List<RunSummary> runs) {}
}
