package io.agenthub.runtime.api;

import io.agenthub.runtime.skill.SkillPack;
import java.nio.file.Path;

public record RunSpec(Path workspace, String sessionId, String instructions, SkillPack skill, String task) {}
