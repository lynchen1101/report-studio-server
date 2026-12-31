package com.reportstudio.ask;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 从指定目录发现并读取 Agent skill（SKILL.md + references）。
 *
 * <p>只读本地配置目录。skill 中的元数据来自 YAML frontmatter，
 * {@code metadata.triggers} 用于服务端自动预加载；未命中的 skill 仍可由模型通过工具按需加载。</p>
 */
@Component
public class AskSkillRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(AskSkillRegistry.class);
    private static final Pattern SKILL_NAME = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");
    private static final long CACHE_TTL_MS = 30_000L;
    private static final long MAX_REFERENCE_BYTES = 128_000L;
    private static final int MAX_REFERENCES = 64;

    private final List<Path> roots;
    private final Set<String> allowedNames;
    private final AtomicBoolean missingRootWarned = new AtomicBoolean(false);
    private final Object loadLock = new Object();
    private volatile Snapshot snapshot;
    private volatile String lastSignature = "";

    @Autowired
    public AskSkillRegistry(@Value("${report-studio.ask.skills-dir:}") String skillsDirs,
                            @Value("${report-studio.ask.skill-names:aps-plan-ask}") String skillNames) {
        this(parseRoots(skillsDirs), parseNames(skillNames));
    }

    AskSkillRegistry(List<Path> roots, Set<String> allowedNames) {
        this.roots = roots == null ? List.of() : List.copyOf(roots);
        this.allowedNames = allowedNames == null ? Set.of() : Set.copyOf(allowedNames);
    }

    static AskSkillRegistry disabled() {
        return new AskSkillRegistry(List.of(), Set.of());
    }

    @PostConstruct
    void preload() {
        if (!roots.isEmpty()) {
            skills();
        }
    }

    public List<AskSkill> skills() {
        if (roots.isEmpty()) {
            return List.of();
        }
        Snapshot current = snapshot;
        long now = System.currentTimeMillis();
        if (current != null && now - current.loadedAt() < CACHE_TTL_MS) {
            return current.skills();
        }
        synchronized (loadLock) {
            current = snapshot;
            now = System.currentTimeMillis();
            if (current != null && now - current.loadedAt() < CACHE_TTL_MS) {
                return current.skills();
            }
            List<AskSkill> loaded = discover();
            snapshot = new Snapshot(now, loaded);
            String signature = loaded.stream()
                    .map(skill -> skill.name() + ":" + skill.body().length() + ":" + skill.references().size())
                    .collect(Collectors.joining(","));
            if (!signature.equals(lastSignature)) {
                lastSignature = signature;
                LOG.info("已加载 {} 个问数 skill：{}", loaded.size(),
                        loaded.stream().map(AskSkill::name).toList());
            }
            return loaded;
        }
    }

    public List<AskSkill> matching(String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        String text = question.toLowerCase(Locale.ROOT);
        return skills().stream()
                .filter(skill -> skill.triggers().stream().anyMatch(trigger -> matchesTrigger(text, trigger)))
                .toList();
    }

    public Optional<AskSkill> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String wanted = name.trim();
        return skills().stream().filter(skill -> skill.name().equals(wanted)).findFirst();
    }

    public Reference readReference(AskSkill skill, String rawPath) {
        if (skill == null) {
            throw new IllegalArgumentException("未指定 skill");
        }
        String wanted = normalizeReferencePath(rawPath);
        String content = skill.references().get(wanted);
        if (content == null) {
            for (Map.Entry<String, String> entry : skill.references().entrySet()) {
                if (entry.getKey().equalsIgnoreCase(wanted)) {
                    wanted = entry.getKey();
                    content = entry.getValue();
                    break;
                }
            }
        }
        if (content == null) {
            throw new IllegalArgumentException("未找到参考文件：" + wanted
                    + "；可用文件：" + String.join("、", skill.referencePaths()));
        }
        return new Reference(wanted, content);
    }

    static String normalizeReferencePath(String raw) {
        String path = raw == null ? "" : raw.trim().replace('\\', '/');
        int hash = path.indexOf('#');
        if (hash >= 0) {
            path = path.substring(0, hash);
        }
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        if (path.startsWith("/") || path.contains("../") || path.equals("..")) {
            throw new IllegalArgumentException("非法的参考文件路径");
        }
        if (!path.startsWith("references/")) {
            path = "references/" + path;
        }
        return path;
    }

    private List<AskSkill> discover() {
        Map<String, AskSkill> loaded = new TreeMap<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                if (missingRootWarned.compareAndSet(false, true)) {
                    LOG.warn("问数 skill 目录不存在，跳过：{}", root);
                }
                continue;
            }
            if (Files.isRegularFile(root.resolve("SKILL.md"))) {
                loadDirectory(root, loaded);
                continue;
            }
            List<Path> children;
            try (Stream<Path> stream = Files.list(root)) {
                children = stream.filter(Files::isDirectory).sorted().toList();
            } catch (IOException ex) {
                LOG.warn("读取问数 skill 目录失败：{}，原因：{}", root, safeMessage(ex));
                continue;
            }
            for (Path child : children) {
                loadDirectory(child, loaded);
            }
        }
        return List.copyOf(loaded.values());
    }

    private void loadDirectory(Path directory, Map<String, AskSkill> loaded) {
        Path skillFile = directory.resolve("SKILL.md");
        if (!Files.isRegularFile(skillFile)) {
            return;
        }
        try {
            Frontmatter frontmatter = parseFrontmatter(Files.readString(skillFile, StandardCharsets.UTF_8));
            String name = stringValue(frontmatter.data().get("name"));
            String description = stringValue(frontmatter.data().get("description"));
            if (!SKILL_NAME.matcher(name).matches() || description.isBlank() || frontmatter.body().isBlank()) {
                LOG.warn("忽略格式不完整的问数 skill：{}", skillFile);
                return;
            }
            if (!allowedNames.isEmpty() && !allowedNames.contains(name)) {
                return;
            }
            if (loaded.containsKey(name)) {
                LOG.warn("发现重复问数 skill {}，保留先加载的目录，忽略：{}", name, directory);
                return;
            }
            List<String> triggers = triggers(frontmatter.data());
            Map<String, String> references = loadReferences(directory);
            loaded.put(name, new AskSkill(name, description, frontmatter.body(), triggers, references));
        } catch (RuntimeException | IOException ex) {
            LOG.warn("加载问数 skill 失败：{}，原因：{}", skillFile, safeMessage(ex));
        }
    }

    private Map<String, String> loadReferences(Path directory) {
        Path referenceRoot = directory.resolve("references");
        if (!Files.isDirectory(referenceRoot)) {
            return Map.of();
        }
        Map<String, String> references = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(referenceRoot, 4)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path file : files) {
                if (references.size() >= MAX_REFERENCES) {
                    LOG.warn("问数 skill 参考文件超过 {} 个，其余忽略：{}", MAX_REFERENCES, directory);
                    break;
                }
                if (Files.size(file) > MAX_REFERENCE_BYTES) {
                    LOG.warn("问数 skill 参考文件过大，跳过：{}", file);
                    continue;
                }
                String key = directory.relativize(file).toString().replace('\\', '/');
                references.put(key, Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (IOException ex) {
            LOG.warn("读取问数 skill 参考文件失败：{}，原因：{}", directory, safeMessage(ex));
        }
        return references;
    }

    private static Frontmatter parseFrontmatter(String text) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        if (lines.length < 3 || !"---".equals(lines[0].trim())) {
            throw new IllegalArgumentException("缺少 YAML frontmatter");
        }
        int end = -1;
        for (int i = 1; i < lines.length; i++) {
            if ("---".equals(lines[i].trim())) {
                end = i;
                break;
            }
        }
        if (end < 0) {
            throw new IllegalArgumentException("YAML frontmatter 未闭合");
        }
        String yamlText = String.join("\n", Arrays.copyOfRange(lines, 1, end));
        String body = String.join("\n", Arrays.copyOfRange(lines, end + 1, lines.length)).trim();
        Object parsed = new Yaml(new SafeConstructor(new LoaderOptions())).load(yamlText);
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("YAML frontmatter 必须是对象");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                data.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return new Frontmatter(data, body);
    }

    private static List<String> triggers(Map<String, Object> data) {
        Object metadata = data.get("metadata");
        if (!(metadata instanceof Map<?, ?> map)) {
            return List.of();
        }
        Object raw = map.get("triggers");
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (raw instanceof Collection<?> collection) {
            for (Object item : collection) {
                addTrigger(out, stringValue(item));
            }
        } else if (raw instanceof String text) {
            for (String part : text.split("[,，]")) {
                addTrigger(out, part);
            }
        }
        return List.copyOf(out);
    }

    private static void addTrigger(Set<String> triggers, String trigger) {
        String value = trigger == null ? "" : trigger.trim();
        if (!value.isEmpty()) {
            triggers.add(value);
        }
    }

    private static boolean matchesTrigger(String text, String trigger) {
        String value = trigger == null ? "" : trigger.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return false;
        }
        boolean startBoundary = isAsciiWord(value.charAt(0));
        boolean endBoundary = isAsciiWord(value.charAt(value.length() - 1));
        String regex = (startBoundary ? "(?<![a-z0-9])" : "")
                + Pattern.quote(value)
                + (endBoundary ? "(?![a-z0-9])" : "");
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(text).find();
    }

    private static boolean isAsciiWord(char value) {
        return (value >= 'a' && value <= 'z') || (value >= '0' && value <= '9');
    }

    private static List<Path> parseRoots(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<Path> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                out.add(Paths.get(value).toAbsolutePath().normalize());
            }
        }
        return out;
    }

    private static Set<String> parseNames(String raw) {
        if (raw == null || raw.isBlank() || raw.contains("*")) {
            return Set.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                out.add(value);
            }
        }
        return out;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String safeMessage(Throwable ex) {
        String message = ex.getMessage();
        return message == null || message.isBlank() ? ex.getClass().getSimpleName() : message;
    }

    private record Frontmatter(Map<String, Object> data, String body) {
    }

    private record Snapshot(long loadedAt, List<AskSkill> skills) {
    }

    public record Reference(String path, String content) {
    }
}
