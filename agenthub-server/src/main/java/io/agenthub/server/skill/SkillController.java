package io.agenthub.server.skill;

import io.agenthub.runtime.skill.SkillPack;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class SkillController {
    private final SkillService skills;

    SkillController(SkillService skills) {
        this.skills = skills;
    }

    @GetMapping("/skills/{name}")
    SkillService.Draft get(@PathVariable String name) {
        return skills.requireDraft(name);
    }

    @PostMapping("/skills")
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Draft create(@RequestBody Markdown draft) {
        return skills.createDraft(new SkillPack(draft.markdown(), Map.of()));
    }

    @PutMapping("/skills/{name}")
    SkillService.Draft edit(@PathVariable String name, @RequestBody DraftUpdate draft) {
        return skills.editDraft(name, draft.markdown(), draft.files(), draft.removeFiles());
    }

    @DeleteMapping("/skills/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteDraft(@PathVariable String name) {
        skills.deleteDraft(name);
    }

    @PostMapping("/skills/generate")
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Draft generate(@RequestBody Generate request) {
        return skills.generateDraft(request.name(), request.request());
    }

    @PostMapping(path = "/skills/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Draft importZip(@RequestParam MultipartFile file) {
        try {
            return skills.createDraft(SkillPack.readZip(file.getInputStream()));
        } catch (IOException e) {
            throw new IllegalArgumentException("ZIP 内容无法读取，请检查文件格式", e);
        }
    }

    @PostMapping("/skills/{name}/publish")
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Release publish(@PathVariable String name) { return skills.publish(name); }
    @GetMapping("/releases/{id}")
    SkillService.Release release(@PathVariable String id) { return skills.requireRelease(id); }

    @DeleteMapping("/releases/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteRelease(@PathVariable String id) {
        skills.deleteRelease(id);
    }

    record Markdown(String markdown) {}
    record DraftUpdate(String markdown, Map<String, String> files, List<String> removeFiles) {}
    record Generate(String name, String request) {}
}
