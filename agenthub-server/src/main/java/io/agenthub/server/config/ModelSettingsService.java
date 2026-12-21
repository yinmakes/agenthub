package io.agenthub.server.config;

import io.agenthub.runtime.agentscope.AgentScopeModels;
import io.agenthub.runtime.api.ModelConfig;
import io.agenthub.server.agent.AgentService;
import io.agenthub.server.credential.RuntimeCredentials;
import io.agenthub.server.credential.SecretVault;
import io.agenthub.server.storage.Catalog;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;

/**
 * 模型管理与运行时切换：维护可持久化的模型配置列表（仅保存凭据引用名，不存储真实密钥），
 * 并在重启时自动恢复上次选中的模型配置；若恢复失败则安全回退到部署默认配置。
 */
@Service
public class ModelSettingsService implements ApplicationRunner {
    public static final String DEPLOYED_ID = "__deployed__";
    public static final String DEMO_ID = "__demo__";

    private static final Logger log = LoggerFactory.getLogger(ModelSettingsService.class);
    private static final Set<String> MODES = Set.of("DEMO", "DASHSCOPE", "OPENAI");
    private static final Set<String> PROFILE_MODES = Set.of("DASHSCOPE", "OPENAI");
    private static final Catalog.Kind<ModelProfile> PROFILES = new Catalog.Kind<>("model_profile", ModelProfile.class);
    private static final Catalog.Kind<ActiveSelection> ACTIVE = new Catalog.Kind<>("model_active", ActiveSelection.class);
    private static final String ACTIVE_KEY = "default";
    private static final String SECRET_PREFIX = "model-profile:";

    /** 页面提交的临时切换设置：mode 为运行模式，引用名为部署配置中的属性名或环境变量名。 */
    public record Settings(String mode, String modelName, String dashScopeKeyRef, String baseUrl,
                           String completionsPath, String openAiKeyRef) {}

    /** 已保存的模型配置项：仅保存连接参数、凭据引用名及脱敏提示，不包含任何真实密钥。 */
    public record ModelProfile(String id, String name, String mode, String modelName,
                               String baseUrl, String completionsPath, String credentialRef,
                               boolean hasSecret, String secretHint) {}

    /** 新增或编辑模型配置项的入参；apiKey 仅在提交时加密写入 {@link SecretVault}，不写入 catalog。 */
    public record ProfileInput(String name, String mode, String modelName,
                               String baseUrl, String completionsPath, String credentialRef,
                               String apiKey, Boolean clearSecret) {}

    private record BaseFields(String name, String mode, String modelName,
                              String baseUrl, String completionsPath) {}

    private record ActiveSelection(String profileId) {}

    /** 页面读取的状态：当前生效配置、是否处于运行时覆盖、已保存模型列表及部署配置里 Key 的可用性。 */
    public record Status(String mode, String modelName, boolean overridden, Settings override,
                         boolean dashScopeKeyConfigured, boolean openAiKeyConfigured, Deployed deployed,
                         String activeProfileId, String activeLabel, List<ModelProfile> profiles) {}

    /** 部署配置的固定值：地址与路径不是密钥，可以回显；Key 只暴露是否已配置。 */
    public record Deployed(String mode, String modelName, String baseUrl, String completionsPath,
                           String dashScopeKeyRef, String openAiKeyRef) {}

    private final RuntimeCredentials credentials;
    private final AgentScopeModels models;
    private final Catalog catalog;
    private final SecretVault secretVault;
    private final ObjectProvider<AgentService> agents;
    private volatile Settings override;
    private volatile String activeProfileId;

    ModelSettingsService(RuntimeCredentials credentials, AgentScopeModels models,
                         Catalog catalog, SecretVault secretVault, ObjectProvider<AgentService> agents) {
        this.credentials = credentials;
        this.models = models;
        this.catalog = catalog;
        this.secretVault = secretVault;
        this.agents = agents;
    }

    @Override
    public void run(ApplicationArguments args) {
        catalog.find(ACTIVE, ACTIVE_KEY).map(ActiveSelection::profileId).ifPresent(id -> {
            try {
                activateInternal(id, false);
            } catch (RuntimeException failure) {
                log.warn("恢复已保存的模型配置 {} 失败，已回退到部署默认配置：{}", id, failure.getMessage());
            }
        });
    }

    public List<ModelProfile> listProfiles() {
        return catalog.list(PROFILES).stream()
                .map(p -> new ModelProfile(p.id(), p.name(), p.mode(), p.modelName(),
                        blankToEmpty(p.baseUrl()), blankToEmpty(p.completionsPath()),
                        blankToEmpty(p.credentialRef()), p.hasSecret(), blankToEmpty(p.secretHint())))
                .toList();
    }

    /** 新增模型配置；activate 为 true 时立即校验并切换为当前生效模型。 */
    public synchronized ModelProfile createProfile(ProfileInput input, boolean activate) {
        BaseFields base = validateBaseFields(input);
        String rawApiKey = blankToEmpty(input.apiKey()).strip();
        String credentialRef = blankToEmpty(input.credentialRef()).strip();
        String id = UUID.randomUUID().toString();
        String secretId = SECRET_PREFIX + id;
        ModelProfile profile;
        String resolvedKey;
        if (!rawApiKey.isBlank()) {
            String hint = secretVault.put(secretId, rawApiKey);
            profile = new ModelProfile(id, base.name(), base.mode(), base.modelName(),
                    base.baseUrl(), base.completionsPath(), "", true, hint);
            resolvedKey = rawApiKey;
        } else {
            resolvedKey = resolveProfileKeyByRef(base.mode(), credentialRef);
            profile = new ModelProfile(id, base.name(), base.mode(), base.modelName(),
                    base.baseUrl(), base.completionsPath(), credentialRef, false, "");
        }
        if (activate) {
            applyWithResolvedKey(profile, resolvedKey);
            catalog.insert(PROFILES, id, profile);
            activeProfileId = id;
            saveActive(id);
        } else {
            catalog.insert(PROFILES, id, profile);
        }
        return profile;
    }

    /** 更新已保存的模型配置；若更新的正是当前生效模型，则同步刷新运行时模型。 */
    public synchronized ModelProfile updateProfile(String id, ProfileInput input) {
        ModelProfile existing = catalog.require(PROFILES, id);
        BaseFields base = validateBaseFields(input);
        String rawApiKey = blankToEmpty(input.apiKey()).strip();
        String credentialRef = blankToEmpty(input.credentialRef()).strip();
        String secretId = SECRET_PREFIX + id;
        ModelProfile updated;
        String resolvedKey;
        if (!rawApiKey.isBlank()) {
            String hint = secretVault.put(secretId, rawApiKey);
            updated = new ModelProfile(id, base.name(), base.mode(), base.modelName(),
                    base.baseUrl(), base.completionsPath(), "", true, hint);
            resolvedKey = rawApiKey;
        } else if (Boolean.TRUE.equals(input.clearSecret()) || !credentialRef.isBlank()) {
            resolvedKey = resolveProfileKeyByRef(base.mode(), credentialRef);
            secretVault.delete(secretId);
            updated = new ModelProfile(id, base.name(), base.mode(), base.modelName(),
                    base.baseUrl(), base.completionsPath(), credentialRef, false, "");
        } else if (existing.hasSecret()) {
            resolvedKey = secretVault.get(secretId)
                    .orElseThrow(() -> new IllegalStateException("已保存的 API Key 不存在，请重新编辑该模型并输入 API Key"));
            String hint = blankToEmpty(existing.secretHint()).isBlank()
                    ? secretVault.hint(secretId).orElse("")
                    : existing.secretHint();
            updated = new ModelProfile(id, base.name(), base.mode(), base.modelName(),
                    base.baseUrl(), base.completionsPath(), "", true, hint);
        } else {
            resolvedKey = resolveProfileKeyByRef(base.mode(), "");
            updated = new ModelProfile(id, base.name(), base.mode(), base.modelName(),
                    base.baseUrl(), base.completionsPath(), "", false, "");
        }
        if (id.equals(activeProfileId)) {
            applyWithResolvedKey(updated, resolvedKey);
        }
        catalog.update(PROFILES, id, updated);
        return updated;
    }

    public boolean existsProfile(String id) {
        if (id == null || id.isBlank()) return false;
        String stripped = id.strip();
        return DEMO_ID.equals(stripped) || catalog.find(PROFILES, stripped).isPresent();
    }

    /** 为单次运行解析智能体指定的模型配置；为空时返回 null 表示沿用全局默认模型。 */
    public ModelConfig resolveForRun(String profileId) {
        if (profileId == null || profileId.isBlank()) return null;
        String id = profileId.strip();
        if (DEMO_ID.equals(id)) return ModelConfig.demo();
        ModelProfile profile = catalog.require(PROFILES, id);
        String resolvedKey = resolveProfileKey(profile);
        if ("DASHSCOPE".equals(profile.mode())) {
            return new ModelConfig("DASHSCOPE", profile.modelName(), resolvedKey, "", "", "");
        }
        String path = blankToEmpty(profile.completionsPath()).strip();
        if (path.isBlank()) path = credentials.modelCompletionsPath();
        return new ModelConfig("OPENAI", profile.modelName(), "", profile.baseUrl(), path, resolvedKey);
    }

    /** 删除已保存的模型配置；若仍被智能体指定则拒绝；若为当前全局默认模型则回退到部署默认配置。 */
    public synchronized void deleteProfile(String id) {
        if (DEPLOYED_ID.equals(id) || DEMO_ID.equals(id)) {
            throw new IllegalArgumentException("内置选项不能删除");
        }
        catalog.require(PROFILES, id);
        List<String> users = agents.getObject().referencingModel(id);
        if (!users.isEmpty()) {
            throw new IllegalArgumentException("该模型配置仍被智能体「" + String.join("」「", users) + "」指定，请先修改智能体模型设置后再删除");
        }
        catalog.delete(PROFILES, id);
        secretVault.delete(SECRET_PREFIX + id);
        if (id.equals(activeProfileId)) {
            reset();
        }
    }

    /** 按标识切换当前生效模型（支持 __deployed__、__demo__ 及已保存的模型配置 ID），并持久化选择。 */
    public synchronized Status activateProfile(String id) {
        return activateInternal(id, true);
    }

    private synchronized Status activateInternal(String id, boolean persist) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("请选择要切换的模型配置");
        }
        if (DEPLOYED_ID.equals(id)) {
            if (persist) {
                reset();
            } else {
                override = null;
                activeProfileId = null;
                models.update(credentials.modelKey(), credentials.modelBaseUrl(), credentials.modelCompletionsPath(),
                        credentials.modelApiKey(), credentials.modelName());
            }
            return status();
        }
        if (DEMO_ID.equals(id)) {
            String demoModel = credentials.modelName();
            models.update("", "", "", "", demoModel);
            override = new Settings("DEMO", demoModel, "", "", "", "");
            activeProfileId = DEMO_ID;
            if (persist) saveActive(DEMO_ID);
            return status();
        }
        ModelProfile profile = catalog.require(PROFILES, id);
        String resolvedKey = resolveProfileKey(profile);
        applyWithResolvedKey(profile, resolvedKey);
        activeProfileId = profile.id();
        if (persist) saveActive(profile.id());
        return status();
    }

    private String resolveProfileKey(ModelProfile profile) {
        return profile.hasSecret()
                ? secretVault.get(SECRET_PREFIX + profile.id())
                        .orElseThrow(() -> new IllegalStateException("已保存的 API Key 不存在，请重新编辑该模型并输入 API Key"))
                : resolveProfileKeyByRef(profile.mode(), profile.credentialRef());
    }

    /** 应用一次临时运行时切换：清除已保存项选中状态，保持与旧接口兼容。 */
    public synchronized Settings apply(Settings next) {
        Settings applied = applyInternal(next);
        activeProfileId = null;
        clearActive();
        return applied;
    }

    /** 清除运行时覆盖与持久化选中状态，回到部署默认配置。 */
    public synchronized void reset() {
        override = null;
        activeProfileId = null;
        clearActive();
        models.update(credentials.modelKey(), credentials.modelBaseUrl(), credentials.modelCompletionsPath(),
                credentials.modelApiKey(), credentials.modelName());
    }

    public Status status() {
        Settings current = override;
        List<ModelProfile> profiles = listProfiles();
        String mode = current == null ? credentials.mode() : current.mode();
        String modelName = current == null ? credentials.modelName() : current.modelName();
        String effectiveActiveId = activeProfileId != null ? activeProfileId : (current == null ? DEPLOYED_ID : null);
        String activeLabel = resolveActiveLabel(effectiveActiveId, mode, modelName, profiles);
        return new Status(mode, modelName, current != null, current,
                !credentials.modelKey().isBlank(), !credentials.modelApiKey().isBlank(),
                new Deployed(credentials.mode(), credentials.modelName(), credentials.modelBaseUrl(),
                        credentials.modelCompletionsPath(), "", ""),
                effectiveActiveId, activeLabel, profiles);
    }

    private Settings applyInternal(Settings next) {
        if (next == null || next.mode() == null || !MODES.contains(next.mode())) {
            throw new IllegalArgumentException("请选择运行模式：离线演示、DashScope 或 OpenAI 兼容");
        }
        String modelName = blankToEmpty(next.modelName()).strip();
        switch (next.mode()) {
            case "DEMO" -> models.update("", "", "", "", modelName.isBlank() ? credentials.modelName() : modelName);
            case "DASHSCOPE" -> {
                if (modelName.isBlank()) throw new IllegalArgumentException("请填写模型名称");
                String key = resolveKey(next.dashScopeKeyRef(), credentials.modelKey(),
                        "DashScope Key", "DASHSCOPE_API_KEY");
                models.update(key, "", "", "", modelName);
            }
            case "OPENAI" -> {
                if (modelName.isBlank()) throw new IllegalArgumentException("请填写模型名称");
                String baseUrl = blankToEmpty(next.baseUrl()).strip();
                if (!baseUrl.matches("https?://\\S+")) throw new IllegalArgumentException("OpenAI Base URL 须以 http(s):// 开头");
                String path = blankToEmpty(next.completionsPath()).strip();
                if (path.isBlank()) path = credentials.modelCompletionsPath();
                if (path.isBlank() || !path.startsWith("/")) throw new IllegalArgumentException("接口路径须以 / 开头，如 /v1/chat/completions");
                String key = resolveKey(next.openAiKeyRef(), credentials.modelApiKey(), "OpenAI Key", "AGENTHUB_MODEL_API_KEY");
                models.update("", baseUrl, path, key, modelName);
            }
            default -> throw new IllegalArgumentException("请选择运行模式：离线演示、DashScope 或 OpenAI 兼容");
        }
        override = new Settings(next.mode(), modelName, blankToEmpty(next.dashScopeKeyRef()).strip(),
                blankToEmpty(next.baseUrl()).strip(), blankToEmpty(next.completionsPath()).strip(),
                blankToEmpty(next.openAiKeyRef()).strip());
        return override;
    }

    private BaseFields validateBaseFields(ProfileInput input) {
        if (input == null) throw new IllegalArgumentException("请填写模型配置");
        String name = blankToEmpty(input.name()).strip();
        if (name.isBlank()) throw new IllegalArgumentException("请填写显示名称");
        if (name.length() > 80) throw new IllegalArgumentException("显示名称不能超过 80 个字符");
        String mode = blankToEmpty(input.mode()).strip();
        if (!PROFILE_MODES.contains(mode)) {
            throw new IllegalArgumentException("请选择模型协议：OpenAI 兼容或 DashScope");
        }
        String modelName = blankToEmpty(input.modelName()).strip();
        if (modelName.isBlank()) throw new IllegalArgumentException("请填写模型名称");
        if (modelName.length() > 120) throw new IllegalArgumentException("模型名称不能超过 120 个字符");
        String baseUrl = "";
        String completionsPath = "";
        if ("OPENAI".equals(mode)) {
            baseUrl = blankToEmpty(input.baseUrl()).strip();
            if (!baseUrl.matches("https?://\\S+")) throw new IllegalArgumentException("OpenAI Base URL 须以 http(s):// 开头");
            completionsPath = blankToEmpty(input.completionsPath()).strip();
            String effectivePath = completionsPath.isBlank() ? credentials.modelCompletionsPath() : completionsPath;
            if (effectivePath.isBlank() || !effectivePath.startsWith("/")) {
                throw new IllegalArgumentException("接口路径须以 / 开头，如 /v1/chat/completions");
            }
        }
        return new BaseFields(name, mode, modelName, baseUrl, completionsPath);
    }

    private String resolveProfileKeyByRef(String mode, String credentialRef) {
        if ("DASHSCOPE".equals(mode)) {
            return resolveKey(credentialRef, credentials.modelKey(), "DashScope Key", "DASHSCOPE_API_KEY");
        }
        return resolveKey(credentialRef, credentials.modelApiKey(), "OpenAI Key", "AGENTHUB_MODEL_API_KEY");
    }

    private void applyWithResolvedKey(ModelProfile profile, String resolvedKey) {
        if ("DASHSCOPE".equals(profile.mode())) {
            models.update(resolvedKey, "", "", "", profile.modelName());
        } else {
            String path = blankToEmpty(profile.completionsPath()).strip();
            if (path.isBlank()) path = credentials.modelCompletionsPath();
            models.update("", profile.baseUrl(), path, resolvedKey, profile.modelName());
        }
        override = toSettings(profile);
    }

    private static Settings toSettings(ModelProfile profile) {
        return "DASHSCOPE".equals(profile.mode())
                ? new Settings("DASHSCOPE", profile.modelName(), profile.credentialRef(), "", "", "")
                : new Settings("OPENAI", profile.modelName(), "", profile.baseUrl(), profile.completionsPath(), profile.credentialRef());
    }

    private static String resolveActiveLabel(String activeId, String mode, String modelName, List<ModelProfile> profiles) {
        if (activeId != null && !DEPLOYED_ID.equals(activeId) && !DEMO_ID.equals(activeId)) {
            for (ModelProfile profile : profiles) {
                if (activeId.equals(profile.id())) return profile.name();
            }
        }
        if ("DEMO".equals(mode)) return "离线演示模型";
        return modelName;
    }

    private void saveActive(String profileId) {
        ActiveSelection value = new ActiveSelection(profileId);
        if (catalog.find(ACTIVE, ACTIVE_KEY).isPresent()) catalog.update(ACTIVE, ACTIVE_KEY, value);
        else catalog.insert(ACTIVE, ACTIVE_KEY, value);
    }

    private void clearActive() {
        if (catalog.find(ACTIVE, ACTIVE_KEY).isPresent()) catalog.delete(ACTIVE, ACTIVE_KEY);
    }

    /** 引用名为空时回退到部署配置的值；填了引用名就按能力登记的同一套规则解析。 */
    private String resolveKey(String reference, String deployed, String type, String configName) {
        String ref = blankToEmpty(reference).strip();
        if (ref.isBlank()) {
            if (deployed.isBlank()) {
                throw new IllegalArgumentException(type + "未在部署配置中设置（" + configName
                        + "），请填写凭据引用名，或切换到其他运行模式");
            }
            return deployed;
        }
        return credentials.resolve(ref, type);
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value;
    }
}
