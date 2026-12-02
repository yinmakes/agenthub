package io.agenthub.runtime.skill;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SkillPackTest {
    private static final String MARKDOWN = "---\nname: report-review\ndescription: 校验报表\n---\n## 核验步骤\n";

    @Test
    void importsStandardDirectoryAndKeepsResources() throws Exception {
        var pack = SkillPack.readZip(zip(Map.of("report-review/SKILL.md", MARKDOWN,
                "report-review/references/checklist.md", "核验来源")));
        assertEquals("report-review", pack.name());
        assertEquals(MARKDOWN, pack.markdown());
        assertArrayEquals("核验来源".getBytes(StandardCharsets.UTF_8), pack.resources().get("references/checklist.md"));
    }

    @Test
    void rejectsPathTraversalAndNameMismatch() throws Exception {
        var traversal = zip(Map.of("report-review/SKILL.md", MARKDOWN, "report-review/../escape", "x"));
        var mismatch = zip(Map.of("wrong-name/SKILL.md", MARKDOWN));
        assertThrows(IllegalArgumentException.class, () -> SkillPack.readZip(traversal));
        assertThrows(IllegalArgumentException.class, () -> SkillPack.readZip(mismatch));
    }

    @Test
    void publishedResourceBytesAreIndependentOfCallers() {
        byte[] source = {1, 2};
        var pack = new SkillPack(MARKDOWN, Map.of("references/data", source));
        source[0] = 9;
        pack.resources().get("references/data")[1] = 8;
        assertArrayEquals(new byte[]{1, 2}, pack.resources().get("references/data"));
    }

    private ByteArrayInputStream zip(Map<String, String> files) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return new ByteArrayInputStream(bytes.toByteArray());
    }
}
