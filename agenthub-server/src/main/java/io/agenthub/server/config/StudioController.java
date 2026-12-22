package io.agenthub.server.config;

import io.agenthub.runtime.api.DockerSandboxConfig;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.agent.AgentService.Agent;
import io.agenthub.server.config.ModelSettingsService.ModelProfile;
import io.agenthub.server.execution.ExecutionService;
import io.agenthub.server.execution.ExecutionService.RunSummary;
import io.agenthub.server.plugin.BuiltinToolCatalog;
import io.agenthub.server.plugin.BuiltinToolCatalog.BuiltinToolGroup;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.security.AccessControl;
import io.agenthub.server.security.AccessControl.Actor;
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
    private final AuthService auth;
    private final DockerSandboxConfig dockerSandbox;

    StudioController(ModelSettingsService modelSettings, CapabilityService capabilities,
                     BuiltinToolCatalog builtinTools, SkillService skills,
                     AgentService agents, ExecutionService execution, AuthService auth,
                     DockerSandboxConfig dockerSandbox) {
        this.modelSettings = modelSettings;
        this.capabilities = capabilities;
        this.builtinTools = builtinTools;
        this.skills = skills;
        this.agents = agents;
        this.execution = execution;
        this.auth = auth;
        this.dockerSandbox = dockerSandbox;
    }

    @GetMapping("/health")
    Map<String, String> health() {
        return Map.of("status", "UP");
    }

    @GetMapping("/studio")
    Overview overview(HttpServletRequest request) {
        var status = modelSettings.status();
        Actor actor = AccessControl.actor(request);
        var runs = actor.isAdmin() ? execution.recent() : execution.recentForOwner(actor.userId());
        var users = (actor.authEnabled() && !actor.isViewer()) ? auth.listActiveDirectory() : List.<AuthService.UserBrief>of();
        var sandbox = new SandboxStatus(dockerSandbox.enabled(), dockerSandbox.image(),
                dockerSandbox.network(), dockerSandbox.memoryMb(), dockerSandbox.cpuCount());
        return new Overview(status.mode(), status.modelName(), status.activeLabel(), status.overridden(),
                capabilities.configuredSources(), status.profiles(), builtinTools.list(),
                capabilities.listFor(actor), skills.draftSummariesFor(actor), skills.releasesFor(actor),
                agents.listFor(actor), runs, users, sandbox);
    }

    record SandboxStatus(boolean dockerEnabled, String image, String network, int memoryMb, long cpus) {}

    record Overview(String mode, String model, String modelLabel, boolean modelOverridden,
                    Map<String, Boolean> externalSources, List<ModelProfile> modelProfiles,
                    List<BuiltinToolGroup> builtinTools, List<Capability> capabilities,
                    List<DraftSummary> drafts, List<ReleaseSummary> releases,
                    List<Agent> agents, List<RunSummary> runs, List<AuthService.UserBrief> users,
                    SandboxStatus sandbox) {}
}
