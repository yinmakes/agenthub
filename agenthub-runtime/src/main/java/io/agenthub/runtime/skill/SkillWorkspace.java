package io.agenthub.runtime.skill;

import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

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

    /** 递归清理单次运行创建的临时技能工作目录；目录不存在时直接返回。 */
    public static void cleanup(Path workspace) throws IOException {
        if (workspace == null || !Files.exists(workspace)) return;
        try (Stream<Path> walk = Files.walk(workspace)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
