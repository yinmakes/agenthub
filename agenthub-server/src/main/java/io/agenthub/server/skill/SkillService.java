package io.agenthub.server.skill;

import io.agenthub.runtime.api.SkillDraftGenerator;
import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.security.AccessControl;
import io.agenthub.server.security.AccessControl.Actor;
import io.agenthub.server.storage.Catalog;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
        return createDraft(pack, null, Actor.local());
    }

    public Draft createDraft(SkillPack pack, String visibility, Actor actor) {
        String ownerId = actor.authEnabled() ? actor.userId() : "";
        String resolvedVisibility = AccessControl.normalizeResourceVisibility(visibility, actor.authEnabled());
        var draft = new Draft(pack.name(), pack, ownerId, resolvedVisibility);
        catalog.insert(DRAFTS, draft.name(), draft);
        return draft;
    }

    public Draft editDraft(String name, String markdown) {
        return editDraft(name, markdown, null, null, null, Actor.local());
    }

    public Draft editDraft(String name, String markdown, Map<String, String> textFiles, List<String> removeFiles) {
        return editDraft(name, markdown, textFiles, removeFiles, null, Actor.local());
    }

    /** 原子更新草稿的 SKILL.md、可见性与可选的文本附带文件（增改/删除），统一经过 SkillPack / QueryManifest / SqlGuard 校验。 */
    public Draft editDraft(String name, String markdown, Map<String, String> textFiles,
                           List<String> removeFiles, String visibility, Actor actor) {
        var previous = catalog.require(DRAFTS, name);
        AccessControl.requireManageable(actor, previous.ownerId(), "无权修改其他用户的技能");
        String nextVisibility = (visibility == null || visibility.isBlank())
                ? previous.visibility()
                : AccessControl.normalizeResourceVisibility(visibility, actor.authEnabled());
        List<Release> ownerReleases = catalog.list(RELEASES).stream()
                .filter(release -> name.equals(release.name()) && AccessControl.sameOwner(previous.ownerId(), release.ownerId()))
                .toList();
        if (AccessControl.SHARED.equals(previous.visibility()) && AccessControl.PRIVATE.equals(nextVisibility)) {
            var blocked = new LinkedHashSet<String>();
            for (Release release : ownerReleases) {
                blocked.addAll(usage.getObject().otherOwnersAgentsUsingRelease(release.id(), previous.ownerId()));
            }
            if (!blocked.isEmpty()) {
                throw new IllegalArgumentException("该技能版本仍被其他用户的智能体「" + String.join("」「", blocked) + "」引用，无法设为私有");
            }
        }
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
        var draft = new Draft(name, pack, previous.ownerId(), nextVisibility);
        catalog.update(DRAFTS, name, draft);
        if (!Objects.equals(previous.visibility(), nextVisibility)) {
            for (Release release : ownerReleases) {
                catalog.update(RELEASES, release.id(), new Release(
                        release.id(), release.name(), release.pack(), release.publishedAt(),
                        release.ownerId(), nextVisibility));
            }
        }
        return draft;
    }

    public void deleteDraft(String name) {
        deleteDraft(name, Actor.local());
    }

    public void deleteDraft(String name, Actor actor) {
        var existing = catalog.require(DRAFTS, name);
        AccessControl.requireManageable(actor, existing.ownerId(), "无权删除其他用户的技能");
        catalog.delete(DRAFTS, name);
    }

    public void deleteRelease(String id) {
        deleteRelease(id, Actor.local());
    }

    public void deleteRelease(String id, Actor actor) {
        var existing = catalog.require(RELEASES, id);
        AccessControl.requireManageable(actor, existing.ownerId(), "无权删除其他用户的技能版本");
        var users = usage.getObject().agentsUsingRelease(id);
        if (!users.isEmpty()) {
            throw new IllegalArgumentException("该技能版本仍被智能体「" + String.join("」「", users) + "」引用，请先切换版本或删除智能体");
        }
        catalog.delete(RELEASES, id);
    }

    public Draft generateDraft(String name, String request) {
        return generateDraft(name, request, null, Actor.local());
    }

    public Draft generateDraft(String name, String request, String visibility, Actor actor) {
        if (name == null || name.length() > 64 || !name.matches("[a-z0-9]+(?:-[a-z0-9]+)*")) {
            throw new IllegalArgumentException("无效的技能 name");
        }
        if (request == null || request.isBlank() || request.length() > 3000) {
            throw new IllegalArgumentException("技能目标须为 1 至 3000 字符");
        }
        List<String> names = capabilities.toolNamesFor(actor);
        var pack = new SkillPack(generator.createDraft(name, request, names), Map.of());
        if (!name.equals(pack.name())) throw new IllegalArgumentException("模型生成的技能名称与指定值不符");
        return createDraft(pack, visibility, actor);
    }

    public Release publish(String name) {
        return publish(name, Actor.local());
    }

    public Release publish(String name, Actor actor) {
        var draft = catalog.require(DRAFTS, name);
        AccessControl.requireManageable(actor, draft.ownerId(), "无权发布其他用户的技能");
        for (var query : draft.pack().queries()) {
            if (capabilities.isReservedToolName(query.name())) {
                throw new IllegalArgumentException("查询名 " + query.name() + " 与运行时保留工具名冲突");
            }
        }
        var release = new Release(UUID.randomUUID().toString(), name, draft.pack(), Instant.now().toString(),
                draft.ownerId(), draft.visibility());
        catalog.insert(RELEASES, release.id(), release);
        return release;
    }

    public Draft requireDraft(String name) {
        return catalog.require(DRAFTS, name);
    }

    public Draft requireReadableDraft(String name, Actor actor) {
        var draft = requireDraft(name);
        AccessControl.requireReadable(actor, draft.ownerId(), draft.visibility(), "无权访问其他用户的技能草稿");
        return draft;
    }

    public Release requireRelease(String id) {
        return catalog.require(RELEASES, id);
    }

    public Release requireReadableRelease(String id, Actor actor) {
        var release = requireRelease(id);
        AccessControl.requireReadable(actor, release.ownerId(), release.visibility(), "无权访问其他用户的技能版本");
        return release;
    }

    public List<Draft> drafts() {
        return catalog.list(DRAFTS);
    }

    public List<DraftSummary> draftSummaries() {
        return draftSummariesFor(Actor.local());
    }

    public List<DraftSummary> draftSummariesFor(Actor actor) {
        return catalog.list(DRAFTS).stream()
                .filter(draft -> AccessControl.canReadResource(actor, draft.ownerId(), draft.visibility()))
                .map(draft -> new DraftSummary(draft.name(), draft.pack().description(),
                        draft.pack().queries().size(), draft.ownerId(), draft.visibility()))
                .toList();
    }

    public List<ReleaseSummary> releases() {
        return releasesFor(Actor.local());
    }

    public List<ReleaseSummary> releasesFor(Actor actor) {
        return catalog.list(RELEASES).stream()
                .filter(release -> AccessControl.canReadResource(actor, release.ownerId(), release.visibility()))
                .map(release -> new ReleaseSummary(release.id(), release.name(), release.publishedAt(),
                        release.pack().description(), release.pack().queries().size(),
                        release.ownerId(), release.visibility()))
                .toList();
    }

    public record Draft(String name, SkillPack pack, String ownerId, String visibility) {
        public Draft {
            ownerId = AccessControl.defaultStoredOwner(ownerId);
            visibility = AccessControl.defaultStoredVisibility(visibility);
        }

        public Draft(String name, SkillPack pack) {
            this(name, pack, "", AccessControl.SHARED);
        }
    }

    public record DraftSummary(String name, String description, int queries, String ownerId, String visibility) {
        public DraftSummary {
            ownerId = AccessControl.defaultStoredOwner(ownerId);
            visibility = AccessControl.defaultStoredVisibility(visibility);
        }
    }

    public record Release(String id, String name, SkillPack pack, String publishedAt, String ownerId, String visibility) {
        public Release {
            ownerId = AccessControl.defaultStoredOwner(ownerId);
            visibility = AccessControl.defaultStoredVisibility(visibility);
        }

        public Release(String id, String name, SkillPack pack, String publishedAt) {
            this(id, name, pack, publishedAt, "", AccessControl.SHARED);
        }
    }

    public record ReleaseSummary(String id, String name, String publishedAt, String description, int queries,
                                 String ownerId, String visibility) {
        public ReleaseSummary {
            ownerId = AccessControl.defaultStoredOwner(ownerId);
            visibility = AccessControl.defaultStoredVisibility(visibility);
        }
    }
}
