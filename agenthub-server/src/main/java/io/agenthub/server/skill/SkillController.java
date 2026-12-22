package io.agenthub.server.skill;

import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.server.security.AccessControl;
import jakarta.servlet.http.HttpServletRequest;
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
    SkillService.Draft get(@PathVariable String name, HttpServletRequest httpRequest) {
        return skills.requireReadableDraft(name, AccessControl.actor(httpRequest));
    }

    @PostMapping("/skills")
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Draft create(@RequestBody Markdown draft, HttpServletRequest httpRequest) {
        return skills.createDraft(new SkillPack(draft.markdown(), Map.of()), draft.visibility(),
                AccessControl.actor(httpRequest));
    }

    @PutMapping("/skills/{name}")
    SkillService.Draft edit(@PathVariable String name, @RequestBody DraftUpdate draft, HttpServletRequest httpRequest) {
        return skills.editDraft(name, draft.markdown(), draft.files(), draft.removeFiles(), draft.visibility(),
                AccessControl.actor(httpRequest));
    }

    @DeleteMapping("/skills/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteDraft(@PathVariable String name, HttpServletRequest httpRequest) {
        skills.deleteDraft(name, AccessControl.actor(httpRequest));
    }

    @PostMapping("/skills/generate")
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Draft generate(@RequestBody Generate request, HttpServletRequest httpRequest) {
        return skills.generateDraft(request.name(), request.request(), request.visibility(),
                AccessControl.actor(httpRequest));
    }

    @PostMapping(path = "/skills/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Draft importZip(@RequestParam MultipartFile file,
                                 @RequestParam(required = false) String visibility,
                                 HttpServletRequest httpRequest) {
        try {
            return skills.createDraft(SkillPack.readZip(file.getInputStream()), visibility,
                    AccessControl.actor(httpRequest));
        } catch (IOException e) {
            throw new IllegalArgumentException("ZIP 内容无法读取，请检查文件格式", e);
        }
    }

    @PostMapping("/skills/{name}/publish")
    @ResponseStatus(HttpStatus.CREATED)
    SkillService.Release publish(@PathVariable String name, HttpServletRequest httpRequest) {
        return skills.publish(name, AccessControl.actor(httpRequest));
    }

    @GetMapping("/releases/{id}")
    SkillService.Release release(@PathVariable String id, HttpServletRequest httpRequest) {
        return skills.requireReadableRelease(id, AccessControl.actor(httpRequest));
    }

    @DeleteMapping("/releases/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteRelease(@PathVariable String id, HttpServletRequest httpRequest) {
        skills.deleteRelease(id, AccessControl.actor(httpRequest));
    }

    record Markdown(String markdown, String visibility) {}
    record DraftUpdate(String markdown, Map<String, String> files, List<String> removeFiles, String visibility) {}
    record Generate(String name, String request, String visibility) {}
}
