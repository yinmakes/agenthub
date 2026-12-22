package io.agenthub.runtime.api;

import io.agenthub.runtime.skill.SkillPack;
import java.nio.file.Path;
import java.util.List;

public record RunSpec(Path workspace, String sessionId, String instructions, SkillPack skill,
                      String task, ModelConfig model, List<ConversationTurn> history,
                      DockerSandboxConfig sandbox) {
    public RunSpec {
        history = history == null ? List.of() : List.copyOf(history);
    }

    public RunSpec(Path workspace, String sessionId, String instructions, SkillPack skill, String task) {
        this(workspace, sessionId, instructions, skill, task, null, List.of(), null);
    }

    public RunSpec(Path workspace, String sessionId, String instructions, SkillPack skill,
                   String task, ModelConfig model) {
        this(workspace, sessionId, instructions, skill, task, model, List.of(), null);
    }

    public RunSpec(Path workspace, String sessionId, String instructions, SkillPack skill,
                   String task, ModelConfig model, List<ConversationTurn> history) {
        this(workspace, sessionId, instructions, skill, task, model, history, null);
    }

    public RunSpec withModel(ModelConfig model) {
        return new RunSpec(workspace, sessionId, instructions, skill, task, model, history, sandbox);
    }

    public RunSpec withHistory(List<ConversationTurn> history) {
        return new RunSpec(workspace, sessionId, instructions, skill, task, model, history, sandbox);
    }

    public RunSpec withSandbox(DockerSandboxConfig sandbox) {
        return new RunSpec(workspace, sessionId, instructions, skill, task, model, history, sandbox);
    }
}
