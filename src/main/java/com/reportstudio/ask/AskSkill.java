package com.reportstudio.ask;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个已加载的 Agent skill。body 为去掉 YAML frontmatter 后的 SKILL.md，
 * references 为可按需读取的参考资料，key 为相对 skill 根目录的路径。
 */
public record AskSkill(
        String name,
        String description,
        String body,
        List<String> triggers,
        Map<String, String> references) {

    public AskSkill {
        name = name == null ? "" : name.trim();
        description = description == null ? "" : description.trim();
        body = body == null ? "" : body.trim();
        triggers = triggers == null ? List.of() : List.copyOf(triggers);
        references = references == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(references));
    }

    public List<String> referencePaths() {
        return List.copyOf(references.keySet());
    }
}
