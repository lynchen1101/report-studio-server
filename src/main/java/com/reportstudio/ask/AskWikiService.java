package com.reportstudio.ask;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 轻量 LLM Wiki：以只读 Markdown/SQL 文件作为知识源，按章节切块并提供检索和读取。
 *
 * <p>知识正文不再进入 skill 或系统提示词。索引只保存在内存中，按文件大小和修改时间检查变化，
 * 因而更新挂载目录里的知识页面不需要重建服务镜像。</p>
 */
@Service
public class AskWikiService {
    private static final Logger LOG = LoggerFactory.getLogger(AskWikiService.class);

    private static final long CACHE_TTL_MS = 30_000L;
    private static final int MAX_CHUNK_CHARS = 4_500;
    private static final int DEFAULT_LIMIT = 6;
    private static final int MAX_LIMIT = 10;
    private static final int SNIPPET_CHARS = 520;
    private static final String SUPPORT_SCOPE = "aps-support";
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of("md", "sql", "txt");
    private static final Set<String> EXCLUDED_DIRS = Set.of("_中间数据", ".git", "node_modules");
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final Pattern ASCII_TOKEN = Pattern.compile("[a-z_][a-z0-9_.$-]{1,}");
    private static final Pattern HAN_RUN = Pattern.compile("[\\p{IsHan}]+");
    private static final Set<String> STOP_ASCII = Set.of(
            "the", "and", "for", "what", "why", "how", "is", "are", "of", "to", "in", "on"
    );
    private static final List<String> STOP_PHRASES = List.of(
            "请问", "帮我查", "帮我", "查询一下", "查询", "统计一下", "统计", "分析一下", "分析",
            "为什么", "为何", "是什么", "什么是", "有哪些", "哪些", "是多少", "多少", "是否",
            "能否", "能不能", "可以", "怎么计算", "怎么算", "如何计算", "如何算", "怎么",
            "如何", "请解释", "解释一下", "解释", "说明一下", "说明", "做成", "图表",
            "柱状图", "折线图", "饼图", "看一下", "看看", "一下"
    );
    private static final List<List<String>> ALIAS_GROUPS = List.of(
            List.of("物料清单", "BOM", "in_bom"),
            List.of("即时库存", "现有库存", "库存总量", "inventory"),
            List.of("可用库存", "可用量"),
            List.of("采购订单", "采购", "PO"),
            List.of("销售订单", "销售", "SO"),
            List.of("任务令", "工单"),
            List.of("齐套率", "欠齐套率", "时欠", "齐套"),
            List.of("欠料", "缺料"),
            List.of("预测冲减", "订单冲减", "冲减"),
            List.of("主生产计划", "主计划", "MPS"),
            List.of("物料需求计划", "MRP")
    );

    private final List<WikiRoot> roots;
    private final Object loadLock = new Object();
    private volatile Snapshot snapshot;
    private volatile long loadedAt;

    @Autowired
    public AskWikiService(@Value("${report-studio.ask.wiki-roots:}") String rootsSpec) {
        this(parseRoots(rootsSpec));
    }

    AskWikiService(List<WikiRoot> roots) {
        this.roots = roots == null ? List.of() : List.copyOf(roots);
    }

    public boolean enabled() {
        return !roots.isEmpty();
    }

    public List<String> scopes() {
        ensureLoaded();
        Snapshot current = snapshot;
        return current == null ? List.of() : current.scopes;
    }

    public int chunkCount() {
        ensureLoaded();
        Snapshot current = snapshot;
        return current == null ? 0 : current.chunks.size();
    }

    public Map<String, Object> search(String query, String scope, int requestedLimit) {
        ensureLoaded();
        String text = query == null ? "" : query.trim();
        int limit = Math.max(1, Math.min(requestedLimit <= 0 ? DEFAULT_LIMIT : requestedLimit, MAX_LIMIT));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", text);
        out.put("scope", scope == null || scope.isBlank() ? "all" : scope.trim());
        out.put("hits", List.of());
        out.put("availableScopes", scopes());
        Snapshot current = snapshot;
        if (current == null || text.isBlank()) {
            return out;
        }
        QueryTerms terms = queryTerms(text);
        if (terms.isEmpty()) {
            return out;
        }
        String wantedScope = scope == null || scope.isBlank() ? "" : scope.trim().toLowerCase(Locale.ROOT);
        List<ScoredChunk> scored = new ArrayList<>();
        for (Chunk chunk : current.chunks) {
            if (!wantedScope.isBlank() && !chunk.scope.equalsIgnoreCase(wantedScope)) {
                continue;
            }
            if (wantedScope.isBlank() && SUPPORT_SCOPE.equals(chunk.scope)) {
                continue;
            }
            int score = score(chunk, terms);
            if (score > 0) {
                scored.add(new ScoredChunk(chunk, score));
            }
        }
        scored.sort(Comparator.comparingInt(ScoredChunk::score).reversed()
                .thenComparing(item -> item.chunk.path));
        List<Map<String, Object>> hits = new ArrayList<>();
        for (ScoredChunk item : scored) {
            if (hits.size() >= limit) {
                break;
            }
            hits.add(hit(item.chunk, item.score, terms));
        }
        out.put("hits", hits);
        out.put("totalChunks", current.chunks.size());
        return out;
    }

    public Map<String, Object> read(String id) {
        ensureLoaded();
        String wanted = id == null ? "" : id.trim();
        if (wanted.isBlank()) {
            throw new IllegalArgumentException("缺少知识条目 id");
        }
        Snapshot current = snapshot;
        Chunk chunk = current == null ? null : current.byId.get(wanted);
        if (chunk == null) {
            throw new IllegalArgumentException("未找到知识条目：" + wanted + "。请先调用 search_knowledge，使用返回的 id。");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", chunk.id);
        out.put("title", chunk.title);
        out.put("section", chunk.section);
        out.put("scope", chunk.scope);
        out.put("source", chunk.source);
        out.put("path", chunk.path);
        out.put("content", chunk.content);
        out.put("charCount", chunk.content.length());
        return out;
    }

    private void ensureLoaded() {
        if (roots.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Snapshot current = snapshot;
        if (current != null && now - loadedAt < CACHE_TTL_MS) {
            return;
        }
        synchronized (loadLock) {
            now = System.currentTimeMillis();
            current = snapshot;
            if (current != null && now - loadedAt < CACHE_TTL_MS) {
                return;
            }
            List<SourceFile> files = scan();
            String signature = signature(files);
            if (current != null && signature.equals(current.signature)) {
                loadedAt = now;
                return;
            }
            snapshot = build(files, signature);
            loadedAt = now;
            Snapshot built = snapshot;
            LOG.info("知识 Wiki 索引已刷新：{} 个片段，{} 个作用域，根目录={}，签名={}",
                    built.chunks.size(), built.scopes.size(), roots.stream().map(WikiRoot::name).toList(),
                    signature.substring(0, Math.min(12, signature.length())));
        }
    }

    private List<SourceFile> scan() {
        List<SourceFile> files = new ArrayList<>();
        for (WikiRoot root : roots) {
            if (!Files.isDirectory(root.path)) {
                LOG.warn("知识 Wiki 根目录不存在，跳过：{}", root.path);
                continue;
            }
            try (Stream<Path> walk = Files.walk(root.path)) {
                walk.filter(Files::isRegularFile)
                        .filter(path -> allowed(root, path))
                        .forEach(path -> {
                            try {
                                files.add(new SourceFile(root, path, Files.size(path), Files.getLastModifiedTime(path).toMillis()));
                            } catch (IOException ex) {
                                LOG.warn("读取知识文件信息失败，跳过：{}，原因：{}", path, ex.getMessage());
                            }
                        });
            } catch (IOException ex) {
                LOG.warn("扫描知识目录失败：{}，原因：{}", root.path, ex.getMessage());
            }
        }
        files.sort(Comparator.comparing(item -> item.root.name + "/" + item.relativePath));
        return files;
    }

    private boolean allowed(WikiRoot root, Path file) {
        Path relative = root.path.relativize(file);
        for (Path part : relative) {
            if (EXCLUDED_DIRS.contains(part.toString())) {
                return false;
            }
        }
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        return SUPPORTED_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private Snapshot build(List<SourceFile> files, String signature) {
        List<Chunk> chunks = new ArrayList<>();
        Map<String, Chunk> byId = new LinkedHashMap<>();
        Set<String> scopes = new LinkedHashSet<>();
        for (SourceFile file : files) {
            String relative = normalizeRelative(file.root.path.relativize(file.path));
            String extension = extension(file.path);
            String scope = scopeFor(file.root.name, relative);
            scopes.add(scope);
            String content;
            try {
                content = Files.readString(file.path, StandardCharsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n');
            } catch (IOException | RuntimeException ex) {
                LOG.warn("读取知识文件失败，跳过：{}，原因：{}", file.path, ex.getMessage());
                continue;
            }
            String title = "md".equals(extension) ? markdownTitle(content, file.path) : baseName(file.path);
            List<Section> sections = "md".equals(extension)
                    ? markdownSections(content, title)
                    : List.of(new Section(title, content));
            String displayPath = file.root.name + "/" + relative;
            int chunkNo = 0;
            for (Section section : sections) {
                for (String part : splitSection(section.content)) {
                    String id = displayPath + "#" + (++chunkNo);
                    String sectionTitle = section.title == null || section.title.isBlank() ? title : section.title;
                    String body = part.trim();
                    if (body.isEmpty()) {
                        continue;
                    }
                    Chunk chunk = new Chunk(
                            id,
                            displayPath,
                            title,
                            sectionTitle,
                            scope,
                            file.root.name,
                            displayPath,
                            body,
                            (title + "\n" + sectionTitle + "\n" + body).toLowerCase(Locale.ROOT)
                    );
                    chunks.add(chunk);
                    byId.put(id, chunk);
                }
            }
        }
        return new Snapshot(List.copyOf(chunks), Map.copyOf(byId), List.copyOf(scopes), signature);
    }

    private static String markdownTitle(String content, Path file) {
        boolean fence = false;
        for (String line : content.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                fence = !fence;
                continue;
            }
            if (!fence) {
                Matcher matcher = HEADING.matcher(line);
                if (matcher.matches() && matcher.group(1).length() == 1) {
                    return cleanHeading(matcher.group(2));
                }
            }
        }
        return baseName(file);
    }

    private static List<Section> markdownSections(String content, String fallbackTitle) {
        List<Section> sections = new ArrayList<>();
        List<String> headings = new ArrayList<>();
        StringBuilder body = new StringBuilder();
        boolean fence = false;
        for (String line : content.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                fence = !fence;
                body.append(line).append('\n');
                continue;
            }
            Matcher matcher = fence ? null : HEADING.matcher(line);
            if (matcher != null && matcher.matches()) {
                flushSection(sections, headings, body, fallbackTitle);
                int level = matcher.group(1).length();
                while (headings.size() < level) {
                    headings.add("");
                }
                for (int i = level - 1; i < headings.size(); i++) {
                    headings.set(i, "");
                }
                headings.set(level - 1, cleanHeading(matcher.group(2)));
            } else {
                body.append(line).append('\n');
            }
        }
        flushSection(sections, headings, body, fallbackTitle);
        if (sections.isEmpty()) {
            sections.add(new Section(fallbackTitle, content));
        }
        return sections;
    }

    private static void flushSection(List<Section> sections, List<String> headings, StringBuilder body, String fallbackTitle) {
        String text = body.toString().trim();
        body.setLength(0);
        if (text.isEmpty()) {
            return;
        }
        List<String> breadcrumb = new ArrayList<>();
        for (String heading : headings) {
            if (heading != null && !heading.isBlank()) {
                breadcrumb.add(heading);
            }
        }
        sections.add(new Section(breadcrumb.isEmpty() ? fallbackTitle : String.join(" › ", breadcrumb), text));
    }

    private static List<String> splitSection(String content) {
        String text = content == null ? "" : content.strip();
        if (text.isEmpty()) {
            return List.of();
        }
        if (text.length() <= MAX_CHUNK_CHARS) {
            return List.of(text);
        }
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (line.length() > MAX_CHUNK_CHARS) {
                if (current.length() > 0) {
                    parts.add(current.toString().strip());
                    current.setLength(0);
                }
                for (int from = 0; from < line.length(); from += MAX_CHUNK_CHARS) {
                    parts.add(line.substring(from, Math.min(line.length(), from + MAX_CHUNK_CHARS)));
                }
                continue;
            }
            if (current.length() + line.length() + 1 > MAX_CHUNK_CHARS && current.length() > 0) {
                parts.add(current.toString().strip());
                current.setLength(0);
            }
            current.append(line).append('\n');
        }
        if (current.length() > 0) {
            parts.add(current.toString().strip());
        }
        return parts.stream().filter(part -> !part.isBlank()).toList();
    }

    private static int score(Chunk chunk, QueryTerms terms) {
        String title = chunk.title.toLowerCase(Locale.ROOT) + "\n" + chunk.section.toLowerCase(Locale.ROOT);
        String haystack = chunk.searchText;
        int matched = 0;
        double value = 0;
        for (String token : terms.ascii) {
            if (haystack.contains(token)) {
                matched++;
                value += Math.min(9.0, 3.0 + token.length() * 0.8);
                if (title.contains(token)) {
                    value += 4.0;
                }
            }
        }
        for (String bigram : terms.bigrams) {
            if (haystack.contains(bigram)) {
                matched++;
                value += 2.0;
                if (title.contains(bigram)) {
                    value += 1.5;
                }
            }
        }
        for (String phrase : terms.phrases) {
            if (phrase.length() >= 3 && haystack.contains(phrase)) {
                matched++;
                value += 10.0;
                if (title.contains(phrase)) {
                    value += 8.0;
                }
            }
        }
        int total = terms.size();
        if (total == 0 || matched == 0) {
            return 0;
        }
        value += 60.0 * matched / total;
        if (matched == total) {
            value += 12.0;
        }
        if (chunk.path.contains("aps-guides/00-knowledge-map.md")) {
            // 导航目录不应压过真正回答问题的正文页面。
            value *= 0.3;
        }
        return (int) Math.round(value);
    }

    private Map<String, Object> hit(Chunk chunk, int score, QueryTerms terms) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", chunk.id);
        out.put("title", chunk.title);
        out.put("section", chunk.section);
        out.put("scope", chunk.scope);
        out.put("source", chunk.source);
        out.put("path", chunk.path);
        out.put("score", score);
        out.put("snippet", snippet(chunk.content, terms));
        return out;
    }

    private static String snippet(String content, QueryTerms terms) {
        String flat = content.replaceAll("\\s+", " ").trim();
        String lower = flat.toLowerCase(Locale.ROOT);
        int found = -1;
        for (String phrase : terms.phrases) {
            int index = phrase.length() >= 3 ? lower.indexOf(phrase) : -1;
            if (index >= 0 && (found < 0 || index < found)) {
                found = index;
            }
        }
        if (found < 0) {
            for (String token : terms.ascii) {
                int index = lower.indexOf(token);
                if (index >= 0 && (found < 0 || index < found)) {
                    found = index;
                }
            }
        }
        if (found < 0) {
            found = 0;
        }
        int start = Math.max(0, found - 120);
        int end = Math.min(flat.length(), start + SNIPPET_CHARS);
        String snippet = flat.substring(start, end);
        return (start > 0 ? "…" : "") + snippet + (end < flat.length() ? "…" : "");
    }

    private static QueryTerms queryTerms(String query) {
        String lower = query.toLowerCase(Locale.ROOT);
        List<String> expanded = new ArrayList<>();
        expanded.add(lower);
        for (List<String> group : ALIAS_GROUPS) {
            boolean hit = false;
            for (String alias : group) {
                if (lower.contains(alias.toLowerCase(Locale.ROOT))) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                for (String alias : group) {
                    if (alias.length() >= 2) {
                        expanded.add(alias.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        Set<String> ascii = new LinkedHashSet<>();
        for (String text : expanded) {
            Matcher asciiMatcher = ASCII_TOKEN.matcher(text);
            while (asciiMatcher.find()) {
                String token = asciiMatcher.group();
                if (token.length() >= 2 && !STOP_ASCII.contains(token)) {
                    ascii.add(token);
                }
            }
        }
        Set<String> chinese = new LinkedHashSet<>();
        for (String text : expanded) {
            Matcher hanMatcher = HAN_RUN.matcher(text);
            while (hanMatcher.find()) {
                chinese.add(hanMatcher.group());
            }
        }
        List<String> phrases = new ArrayList<>();
        Set<String> bigrams = new LinkedHashSet<>();
        for (String run : chinese) {
            String cleaned = run;
            for (String stop : STOP_PHRASES) {
                cleaned = cleaned.replace(stop, " ");
            }
            for (String token : cleaned.split("\\s+")) {
                String phrase = token.trim();
                if (phrase.length() >= 2) {
                    phrases.add(phrase);
                }
                if (phrase.length() >= 2) {
                    for (int i = 0; i + 2 <= phrase.length(); i++) {
                        bigrams.add(phrase.substring(i, i + 2));
                    }
                }
            }
        }
        return new QueryTerms(List.copyOf(ascii), List.copyOf(bigrams), List.copyOf(phrases));
    }

    private static String scopeFor(String rootName, String relativePath) {
        if ("aps".equals(rootName)) {
            return relativePath.startsWith("support/") ? SUPPORT_SCOPE : "aps";
        }
        if ("curated".equals(rootName)) {
            if (relativePath.startsWith("report-studio/")) {
                return "report-studio";
            }
            if (relativePath.startsWith("aps-guides/")) {
                return "aps-guides";
            }
            return "curated";
        }
        return rootName == null || rootName.isBlank() ? "wiki" : rootName;
    }

    private static String signature(List<SourceFile> files) {
        StringBuilder out = new StringBuilder();
        for (SourceFile file : files) {
            out.append(file.root.name).append('/').append(file.relativePath)
                    .append(':').append(file.size).append(':').append(file.modified).append('\n');
        }
        return Integer.toHexString(out.toString().hashCode()) + "-" + files.size();
    }

    private static List<WikiRoot> parseRoots(String spec) {
        if (spec == null || spec.isBlank()) {
            return List.of();
        }
        List<WikiRoot> out = new ArrayList<>();
        for (String raw : spec.split("[,;]")) {
            String item = raw.trim();
            if (item.isEmpty()) {
                continue;
            }
            String name = "";
            String value = item;
            int separator = item.indexOf('=');
            if (separator > 0) {
                name = item.substring(0, separator).trim();
                value = item.substring(separator + 1).trim();
            }
            Path path = Paths.get(value).toAbsolutePath().normalize();
            if (name.isBlank()) {
                Path fileName = path.getFileName();
                name = fileName == null ? "wiki" : fileName.toString();
            }
            out.add(new WikiRoot(name, path));
        }
        return List.copyOf(out);
    }

    private static String normalizeRelative(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static String extension(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String baseName(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String cleanHeading(String heading) {
        return heading == null ? "" : heading.replaceAll("\\s+", " ").trim();
    }

    record WikiRoot(String name, Path path) {
    }

    private record SourceFile(WikiRoot root, Path path, String relativePath, long size, long modified) {
        SourceFile(WikiRoot root, Path path, long size, long modified) {
            this(root, path, normalizeRelative(root.path.relativize(path)), size, modified);
        }
    }

    private record Section(String title, String content) {
    }

    private record Chunk(String id, String pageId, String title, String section, String scope,
                         String source, String path, String content, String searchText) {
    }

    private record ScoredChunk(Chunk chunk, int score) {
    }

    private record Snapshot(List<Chunk> chunks, Map<String, Chunk> byId, List<String> scopes, String signature) {
    }

    private record QueryTerms(List<String> ascii, List<String> bigrams, List<String> phrases) {
        int size() {
            return ascii.size() + bigrams.size() + phrases.size();
        }

        boolean isEmpty() {
            return size() == 0;
        }
    }
}
