package io.agenthub.server.skill;

import io.agenthub.runtime.api.SkillDraftGenerator;
import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.storage.Catalog;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

@Service
public class SkillService {
    public static final Catalog.Kind<Draft> DRAFTS = new Catalog.Kind<>("draft", Draft.class);

    public static final Catalog.Kind<Release> RELEASES = new Catalog.Kind<>("release", Release.class);

    private final Catalog catalog;
    private final CapabilityService capabilities;
    private final SkillDraftGenerator generator;
    private final ObjectProvider<SkillUsage> usage;

    SkillService(Catalog catalog, CapabilityService capabilities, SkillDraftGenerator generator,
                 ObjectProvider<SkillUsage> usage) {
        this.catalog = catalog;
        this.capabilities = capabilities;
        this.generator = generator;
        this.usage = usage;
    }

    public Draft createDraft(SkillPack pack) {
        var draft = new Draft(pack.name(), pack);
        catalog.insert(DRAFTS, draft.name(), draft);
        return draft;
    }

    public Draft editDraft(String name, String markdown) {
        return editDraft(name, markdown, null, null);
    }

    /** 原子更新草稿的 SKILL.md 与可选的文本附带文件（增改/删除），统一经过 SkillPack / QueryManifest / SqlGuard 校验。 */
    public Draft editDraft(String name, String markdown, Map<String, String> textFiles, List<String> removeFiles) {
        var previous = catalog.require(DRAFTS, name);
        var nextResources = new LinkedHashMap<String, byte[]>(previous.pack().resources());
        if (removeFiles != null) {
            for (String path : removeFiles) {
                if (path != null && !path.isBlank()) nextResources.remove(path.strip());
            }
        }
        if (textFiles != null) {
            for (var entry : textFiles.entrySet()) {
                String path = entry.getKey() == null ? "" : entry.getKey().strip();
                if (path.isEmpty()) throw new IllegalArgumentException("附带文件路径不能为空");
                String content = entry.getValue() == null ? "" : entry.getValue();
                nextResources.put(path, content.getBytes(StandardCharsets.UTF_8));
            }
        }
        var pack = new SkillPack(markdown, nextResources);
        if (!name.equals(pack.name())) throw new IllegalArgumentException("编辑时须保留技能 name");
        var draft = new Draft(name, pack);
        catalog.update(DRAFTS, name, draft);
        return draft;
    }

    public void deleteDraft(String name) {
        catalog.require(DRAFTS, name);
        catalog.delete(DRAFTS, name);
    }

    public void deleteRelease(String id) {
        catalog.require(RELEASES, id);
        var users = usage.getObject().agentsUsingRelease(id);
        if (!users.isEmpty()) {
            throw new IllegalArgumentException("该技能版本仍被智能体「" + String.join("」「", users) + "」引用，请先切换版本或删除智能体");
        }
        catalog.delete(RELEASES, id);
    }

    public Draft generateDraft(String name, String request) {
        if (name == null || name.length() > 64 || !name.matches("[a-z0-9]+(?:-[a-z0-9]+)*")) {
            throw new IllegalArgumentException("无效的技能 name");
        }
        if (request == null || request.isBlank() || request.length() > 3000) {
            throw new IllegalArgumentException("技能目标须为 1 至 3000 字符");
        }
        List<String> names = capabilities.toolNames();
        var pack = new SkillPack(generator.createDraft(name, request, names), Map.of());
        if (!name.equals(pack.name())) throw new IllegalArgumentException("模型生成的技能名称与指定值不符");
        return createDraft(pack);
    }

    public Release publish(String name) {
        var draft = catalog.require(DRAFTS, name);
        for (var query : draft.pack().queries()) {
            if (capabilities.isReservedToolName(query.name())) {
                throw new IllegalArgumentException("查询名 " + query.name() + " 与运行时保留工具名冲突");
            }
        }
        var release = new Release(UUID.randomUUID().toString(), name, draft.pack(), Instant.now().toString());
        catalog.insert(RELEASES, release.id(), release);
        return release;
    }

    public Draft requireDraft(String name) {
        return catalog.require(DRAFTS, name);
    }

    public Release requireRelease(String id) {
        return catalog.require(RELEASES, id);
    }

    public List<Draft> drafts() {
        return catalog.list(DRAFTS);
    }

    public List<DraftSummary> draftSummaries() {
        return catalog.list(DRAFTS).stream()
                .map(draft -> new DraftSummary(draft.name(), draft.pack().description(), draft.pack().queries().size()))
                .toList();
    }

    public List<ReleaseSummary> releases() {
        return catalog.list(RELEASES).stream()
                .map(release -> new ReleaseSummary(release.id(), release.name(), release.publishedAt(),
                        release.pack().description(), release.pack().queries().size()))
                .toList();
    }

    public record Draft(String name, SkillPack pack) {}
    public record DraftSummary(String name, String description, int queries) {}
    public record Release(String id, String name, SkillPack pack, String publishedAt) {}
    public record ReleaseSummary(String id, String name, String publishedAt, String description, int queries) {}
}
