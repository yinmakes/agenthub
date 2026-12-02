package io.agenthub.runtime.skill;

import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class SkillWorkspace {
    private SkillWorkspace() {}

    public static FileSystemSkillRepository prepare(Path workspace, SkillPack skill) throws IOException {
        Path skillRoot = Files.createDirectories(workspace.resolve("published-skills"));
        Path directory = Files.createDirectory(skillRoot.resolve(skill.name()));
        Files.writeString(directory.resolve("SKILL.md"), skill.markdown());
        for (var entry : skill.resources().entrySet()) {
            Path file = directory.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, entry.getValue());
        }
        return new FileSystemSkillRepository(skillRoot, false);
    }
}
