package com.reportstudio.ask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskSkillRegistryTest {
    @TempDir
    Path tempDir;

    private Path writeSkill(String name, String triggers, String body, String reference) throws IOException {
        Path directory = tempDir.resolve(name);
        Files.createDirectories(directory.resolve("references"));
        Files.writeString(directory.resolve("SKILL.md"), """
                ---
                name: %s
                description: "APS 测试 skill"
                metadata:
                  triggers:
                %s
                ---
                %s
                """.formatted(name, triggers, body), StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("references/01-rules.md"), reference, StandardCharsets.UTF_8);
        return directory;
    }

    @Test
    void discoversFiltersAndAutoMatchesSkill() throws Exception {
        Path aps = writeSkill("aps-plan-ask", "    - APS\n    - MFP\n    - 预测冲减",
                "# 测试 skill\n\nSKILL_BODY_MARKER", "REFERENCE_MARKER");
        writeSkill("internal-ask-data", "    - 报表", "# 其他 skill", "其他参考");

        AskSkillRegistry registry = new AskSkillRegistry(List.of(tempDir), Set.of("aps-plan-ask"));
        List<AskSkill> skills = registry.skills();

        assertEquals(1, skills.size());
        AskSkill skill = skills.get(0);
        assertEquals("aps-plan-ask", skill.name());
        assertEquals("APS 测试 skill", skill.description());
        assertTrue(skill.body().contains("SKILL_BODY_MARKER"));
        assertFalse(skill.body().contains("description:"));
        assertEquals(List.of("APS", "MFP", "预测冲减"), skill.triggers());
        assertEquals(List.of("references/01-rules.md"), skill.referencePaths());
        assertEquals("REFERENCE_MARKER", registry.readReference(skill, "01-rules.md").content());
        assertEquals("references/01-rules.md", registry.readReference(skill, "references/01-rules.md#x").path());

        assertEquals("aps-plan-ask", registry.matching("MFP_OPT_CAP_ALLOCATION_FLAG 是做什么的").get(0).name());
        assertEquals(1, registry.matching("预测冲减怎么算").size());
        assertTrue(registry.matching("maps and charts").isEmpty());
        assertTrue(registry.matching("普通报表查询").isEmpty());
        assertTrue(registry.find("aps-plan-ask").isPresent());
        assertTrue(registry.find("internal-ask-data").isEmpty());

        AskSkillRegistry direct = new AskSkillRegistry(List.of(aps), Set.of("aps-plan-ask"));
        assertEquals(1, direct.skills().size());
    }

    @Test
    void rejectsInvalidReferencePathsAndUnknownFiles() throws Exception {
        writeSkill("aps-plan-ask", "    - APS", "# 测试", "REFERENCE_MARKER");
        AskSkillRegistry registry = new AskSkillRegistry(List.of(tempDir), Set.of("aps-plan-ask"));
        AskSkill skill = registry.skills().get(0);

        assertThrows(IllegalArgumentException.class,
                () -> registry.readReference(skill, "../SKILL.md"));
        assertThrows(IllegalArgumentException.class,
                () -> registry.readReference(skill, "missing.md"));
        assertThrows(IllegalArgumentException.class,
                () -> registry.readReference(null, "01-rules.md"));
    }

    @Test
    void disabledRegistryHasNoSkills() {
        assertTrue(AskSkillRegistry.disabled().skills().isEmpty());
        assertTrue(AskSkillRegistry.disabled().matching("MFP").isEmpty());
        assertTrue(AskToolSchema.tools(false).stream().noneMatch(tool -> "load_skill".equals(nameOf(tool))));
        assertTrue(AskToolSchema.tools(true).stream().anyMatch(tool -> "load_skill".equals(nameOf(tool))));
        assertTrue(AskToolSchema.tools(true).stream().anyMatch(tool -> "read_skill_reference".equals(nameOf(tool))));
    }

    private static String nameOf(Object tool) {
        if (tool instanceof java.util.Map<?, ?> map && map.get("function") instanceof java.util.Map<?, ?> function) {
            return String.valueOf(function.get("name"));
        }
        return "";
    }
}
