package io.agenthub.server.skill;

import io.agenthub.runtime.skill.SkillPack;
import java.io.IOException;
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

    @PostMapping("/skills")
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Draft create(@RequestBody Markdown draft) {
        return skills.createDraft(new SkillPack(draft.markdown(), Map.of()));
    }

    @PutMapping("/skills/{name}")
    SkillService.Draft edit(@PathVariable String name, @RequestBody Markdown draft) {
        return skills.editDraft(name, draft.markdown());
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

    record Markdown(String markdown) {}
    record Generate(String name, String request) {}
}
