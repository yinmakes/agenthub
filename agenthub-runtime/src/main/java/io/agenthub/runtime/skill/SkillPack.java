package io.agenthub.runtime.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.agenthub.runtime.skill.query.QueryDefinition;
import io.agenthub.runtime.skill.query.QueryManifest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

public record SkillPack(String markdown, Map<String, byte[]> resources) {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ENTRIES = 128;
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern FRONT_MATTER = Pattern.compile("\\A---\\R([\\s\\S]*?)\\R---(?:\\R|\\z)");
    private static final Pattern RESERVED = Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(?:\\..*)?");

    public SkillPack {
        metadata(markdown);
        resources = resources == null ? Map.of() : resources;
        int total = markdown.getBytes(StandardCharsets.UTF_8).length;
        Set<String> files = new HashSet<>(Set.of("skill.md"));
        for (var entry : resources.entrySet()) {
            validatePath(entry.getKey());
            if (!files.add(entry.getKey().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("技能包有重复文件");
            }
            total += entry.getValue().length;
            if (total > MAX_BYTES) throw new IllegalArgumentException("技能包超过 2 MiB");
        }
        if (resources.size() >= MAX_ENTRIES) throw new IllegalArgumentException("技能包文件过多");
        for (String file : files) {
            for (int slash = file.indexOf('/'); slash >= 0; slash = file.indexOf('/', slash + 1)) {
                if (files.contains(file.substring(0, slash))) {
                    throw new IllegalArgumentException("技能包内文件和目录重名");
                }
            }
        }
        resources = copyResources(resources);
        QueryManifest.read(resources);
    }

    /** 技能包携带的查询定义；保存、导入和发布时都会校验清单与 SQL 的一致性。 */
    public List<QueryDefinition> queries() {
        return QueryManifest.read(resources);
    }

    @Override
    public Map<String, byte[]> resources() {
        return copyResources(resources);
    }

    private static Map<String, byte[]> copyResources(Map<String, byte[]> source) {
        if (source.isEmpty()) return Map.of();
        Map<String, byte[]> copy = new HashMap<>();
        source.forEach((name, bytes) -> copy.put(name, bytes.clone()));
        return Map.copyOf(copy);
    }

    public String name() {
        return metadata(markdown).path("name").textValue();
    }

    public String description() {
        return metadata(markdown).path("description").textValue();
    }

    public static SkillPack readZip(InputStream input) throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        Set<String> entries = new HashSet<>();
        int remaining = MAX_BYTES;
        try (var zip = new ZipInputStream(input, StandardCharsets.UTF_8)) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String path = entry.getName();
                if (entry.isDirectory()) path = path.substring(0, path.length() - 1);
                validatePath(path);
                if (!entries.add(path.toLowerCase(Locale.ROOT)) || entries.size() > MAX_ENTRIES) {
                    throw new IllegalArgumentException("ZIP 有重复路径或条目过多");
                }
                byte[] content = zip.readNBytes(remaining + 1);
                remaining -= content.length;
                if (remaining < 0) throw new IllegalArgumentException("ZIP 解压后超过 2 MiB");
                if (!entry.isDirectory()) files.put(path, content);
            }
        }
        if (files.containsKey("SKILL.md")) return fromFiles(files, null);
        var roots = files.keySet().stream().filter(path -> path.endsWith("/SKILL.md"))
                .filter(path -> path.indexOf('/') == path.lastIndexOf('/')).toList();
        if (roots.size() != 1) throw new IllegalArgumentException("ZIP 必须包含一个技能目录及 SKILL.md");
        String root = roots.getFirst().split("/")[0];
        Map<String, byte[]> relative = new HashMap<>();
        files.forEach((path, bytes) -> {
            if (!path.startsWith(root + "/")) throw new IllegalArgumentException("ZIP 包含技能目录以外的文件");
            relative.put(path.substring(root.length() + 1), bytes);
        });
        return fromFiles(relative, root);
    }

    private static SkillPack fromFiles(Map<String, byte[]> files, String root) throws IOException {
        byte[] markdown = files.remove("SKILL.md");
        var pack = new SkillPack(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(markdown)).toString(), files);
        if (root != null && !root.equals(pack.name())) throw new IllegalArgumentException("技能目录名必须与 name 一致");
        return pack;
    }

    private static JsonNode metadata(String markdown) {
        if (markdown == null || markdown.length() > 65536) throw new IllegalArgumentException("SKILL.md 必须在 64 Ki 字符以内");
        var match = FRONT_MATTER.matcher(markdown);
        if (!match.find()) throw new IllegalArgumentException("SKILL.md 需要 YAML 头部");
        try {
            var fields = YAML.readTree(match.group(1));
            if (fields == null || !fields.isObject()) throw new IllegalArgumentException("YAML 头部必须为键值对象");
            String name = fields.path("name").textValue();
            String description = fields.path("description").textValue();
            if (name == null || name.length() > 64 || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("name 须由小写字母、数字和单连字符组成，最多 64 字符");
            }
            validatePath(name);
            if (description == null || description.isBlank() || description.length() > 1024) {
                throw new IllegalArgumentException("description 须为 1 至 1024 字符的文本");
            }
            return fields;
        } catch (IOException e) {
            throw new IllegalArgumentException("无法解析 SKILL.md 的 YAML 头部", e);
        }
    }

    private static void validatePath(String path) {
        if (path.length() > 200) throw new IllegalArgumentException("技能文件路径太长");
        for (String part : path.split("/", -1)) {
            if (!part.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_. -]*")
                    || part.endsWith(".") || part.endsWith(" ") || RESERVED.matcher(part).matches()) {
                throw new IllegalArgumentException("技能文件路径无效");
            }
        }
    }
}
