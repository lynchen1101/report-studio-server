package com.reportstudio.ask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskWikiServiceTest {
    @TempDir
    Path tempDir;

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> hits(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("hits");
    }

    private AskWikiService service() throws Exception {
        Path aps = tempDir.resolve("aps");
        Path support = aps.resolve("support");
        Path engine = aps.resolve("engine");
        Path curated = tempDir.resolve("curated");
        Path guides = curated.resolve("aps-guides");
        Path reports = curated.resolve("report-studio");
        Files.createDirectories(support);
        Files.createDirectories(engine);
        Files.createDirectories(guides);
        Files.createDirectories(reports);

        Files.writeString(engine.resolve("MRP.md"), """
                # MRP 引擎

                ## 供需平衡

                供需平衡为负说明该时段存在缺口，不能把负数简单相加成总缺口。

                ## 日期

                计划开工日之后第 14 个工作日排到次日，工作日不能换成自然日。
                """, StandardCharsets.UTF_8);
        Files.writeString(guides.resolve("01-workbench.md"), """
                # 工作台

                ## 计划桶

                W1-W9 是周计划桶，M1-M6 是月计划桶，两套口径不能直接相加。
                """, StandardCharsets.UTF_8);
        Files.writeString(reports.resolve("07-catalog.md"), """
                # 运营报表目录

                ## 报表 16 物料计划准确率

                    数据集 6 的 SQL 只接受 DUN-DAY 和 DUN-TIME，查询 DUN-WEEK 会被过滤为空。
                """, StandardCharsets.UTF_8);
        Files.writeString(reports.resolve("08-metrics.md"), """
                # 指标口径

                ## 物料计划准确率

                    业务已确认物料计划准确率只支持 DUN-DAY 和 DUN-TIME，DUN-WEEK 会被过滤为空。
                """, StandardCharsets.UTF_8);
        Files.writeString(support.resolve("master-data.md"), """
                # 开发说明

                SECRET_SUPPORT_ONLY 只供开发排查使用。
                """, StandardCharsets.UTF_8);
        StringBuilder longText = new StringBuilder("# 长文档\n\n## 大段说明\n\n");
        for (int i = 0; i < 260; i++) {
            longText.append("第").append(i).append("段：").append("知识片段".repeat(45)).append("\n\n");
        }
        Files.writeString(engine.resolve("Long.md"), longText.toString(), StandardCharsets.UTF_8);

        return new AskWikiService(List.of(
                new AskWikiService.WikiRoot("aps", aps),
                new AskWikiService.WikiRoot("curated", curated)
        ));
    }

    @Test
    void searchesReportKnowledgeAndReadsTheHit() throws Exception {
        AskWikiService service = service();

        Map<String, Object> result = service.search("DUN-WEEK 数据集 6 SQL 怎么算", "report-studio", 6);
        List<Map<String, Object>> hits = hits(result);

        assertFalse(hits.isEmpty());
        assertTrue(hits.stream().anyMatch(hit -> String.valueOf(hit.get("title")).contains("运营报表目录")));
        assertEquals(List.of("aps", "aps-support", "aps-guides", "report-studio"), service.scopes());
        String id = String.valueOf(hits.get(0).get("id"));
        Map<String, Object> pageBody = service.read(id);
        assertFalse(String.valueOf(pageBody.get("content")).isBlank());
        assertTrue(hits.stream().limit(5).map(hit -> service.read(String.valueOf(hit.get("id"))))
                .map(entry -> String.valueOf(entry.get("content")))
                .anyMatch(content -> content.contains("DUN-DAY")));
    }

    @Test
    void searchesChineseByHeadingAndBigrams() throws Exception {
        AskWikiService service = service();

        List<Map<String, Object>> daily = hits(service.search("为什么排到次日", null, 6));

        assertFalse(daily.isEmpty());
        assertTrue(daily.stream().anyMatch(hit -> String.valueOf(hit.get("title")).contains("MRP 引擎")));
    }

    @Test
    void excludesSupportByDefaultButAllowsExplicitSupportScope() throws Exception {
        AskWikiService service = service();

        assertTrue(hits(service.search("SECRET_SUPPORT_ONLY", null, 6)).isEmpty());
        List<Map<String, Object>> support = hits(service.search("SECRET_SUPPORT_ONLY", "aps-support", 6));
        assertFalse(support.isEmpty());
        assertEquals("aps-support", support.get(0).get("scope"));
    }

    @Test
    void largeMarkdownSectionIsSplitAndReadable() throws Exception {
        AskWikiService service = service();

        assertTrue(service.chunkCount() > 5);
        assertFalse(hits(service.search("知识片段", "aps", 6)).isEmpty());
        String id = String.valueOf(hits(service.search("知识片段", "aps", 6)).get(0).get("id"));
        Map<String, Object> page = service.read(id);
        assertTrue(String.valueOf(page.get("content")).length() <= 4500);
    }

    @Test
    void unknownEntryIsRejected() throws Exception {
        AskWikiService service = service();

        assertThrows(IllegalArgumentException.class, () -> service.read("missing#1"));
        assertTrue(hits(service.search("   ", null, 6)).isEmpty());
    }
}
