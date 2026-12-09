package com.reportstudio.template;

import com.reportstudio.export.ExcelExporter;
import com.reportstudio.model.CellBinding;
import com.reportstudio.model.CellData;
import com.reportstudio.model.CellStyle;
import com.reportstudio.model.MergeRegion;
import com.reportstudio.model.ReportGroup;
import com.reportstudio.model.ReportTemplate;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TemplateExpanderTest {
    private final TemplateExpander expander = new TemplateExpander();

    @Test
    void expandsDetailBandAndKeepsStyle() throws Exception {
        ReportTemplate template = blank(6, 3);
        template.getMerges().add(new MergeRegion(0, 0, 1, 3));
        template.getCells().put("0,0", cell("人员名单", style()));
        template.getCells().put("1,0", cell("姓名", null));
        template.getCells().put("1,1", cell("工资", null));
        template.getCells().put("2,0", binding("staff", "name", "down", style()));
        template.getCells().put("2,1", binding("staff", "salary_money", "down", null));
        template.getCells().put("2,2", binding("staff", "dept", "value", null));
        template.getMerges().add(new MergeRegion(2, 2, 1, 1));
        template.getCells().put("4,0", cell("备注", null));

        Map<String, List<Map<String, Object>>> data = Map.of("staff", List.of(
                row("小红", new BigDecimal("33.000"), "研发"),
                row("孙亦菲", new BigDecimal("6000"), "销售"),
                row("龙佳昊", new BigDecimal("5000.50"), "销售")
        ));

        ReportTemplate expanded = expander.expand(template, data);
        assertEquals(8, expanded.getRowCount());
        assertEquals("人员名单", expanded.getCells().get("0,0").getText());
        assertTrue(expanded.getCells().get("0,0").getStyle().getBold());
        assertEquals("小红", expanded.getCells().get("2,0").getText());
        assertEquals("33", expanded.getCells().get("2,1").getText());
        assertEquals("研发", expanded.getCells().get("2,2").getText());
        assertEquals("孙亦菲", expanded.getCells().get("3,0").getText());
        assertEquals("6000", expanded.getCells().get("3,1").getText());
        assertEquals("龙佳昊", expanded.getCells().get("4,0").getText());
        assertEquals("5000.5", expanded.getCells().get("4,1").getText());
        assertEquals("备注", expanded.getCells().get("6,0").getText());
        assertEquals(1, expanded.getMerges().stream().filter(m -> m.getR() == 0 && m.getColSpan() == 3).count());
        assertTrue(expanded.getCells().get("2,0").getStyle().getBold());
        assertEquals(null, expanded.getCells().get("2,0").getBinding());

        byte[] xlsx = new ExcelExporter().export("人员名单", expanded);
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            DataFormatter formatter = new DataFormatter();
            var sheet = book.getSheetAt(0);
            assertEquals("人员名单", formatter.formatCellValue(sheet.getRow(0).getCell(0)));
            assertEquals("孙亦菲", formatter.formatCellValue(sheet.getRow(3).getCell(0)));
            assertEquals("备注", formatter.formatCellValue(sheet.getRow(6).getCell(0)));
            assertEquals(1, sheet.getNumMergedRegions());
            var style = (org.apache.poi.xssf.usermodel.XSSFCellStyle) sheet.getRow(2).getCell(0).getCellStyle();
            assertTrue(style.getFont().getBold());
        }
    }

    @Test
    void groupsDetailsAndEvaluatesFormulas() {
        ReportTemplate template = blank(5, 4);
        template.getCells().put("1,0", cell("=ROW()", null));
        template.getCells().put("1,1", binding("staff", "name", "down", null));
        template.getCells().put("1,2", binding("staff", "dept", "down", null));
        template.getCells().put("1,3", binding("staff", "salary_money", "down", null));
        template.getCells().put("3,0", cell("=COUNT(staff.name)", null));
        template.getCells().put("3,3", cell("=SUM(staff.salary_money)", null));
        ReportGroup group = new ReportGroup();
        group.setField("dept");
        template.setGroup(group);

        ReportTemplate expanded = expander.expand(template, Map.of("staff", List.of(
                row("小红", new BigDecimal("33"), "研发"),
                row("孙亦菲", new BigDecimal("6000"), "销售"),
                row("龙佳昊", new BigDecimal("5000.50"), "销售")
        )));

        assertEquals("1", expanded.getCells().get("1,0").getText());
        assertEquals("小红", expanded.getCells().get("1,1").getText());
        assertEquals("小计", expanded.getCells().get("2,2").getText());
        assertEquals("33", expanded.getCells().get("2,3").getText());
        assertEquals("2", expanded.getCells().get("3,0").getText());
        assertEquals("孙亦菲", expanded.getCells().get("3,1").getText());
        assertEquals("3", expanded.getCells().get("4,0").getText());
        assertEquals("", expanded.getCells().get("5,0").getText());
        assertEquals("小计", expanded.getCells().get("5,2").getText());
        assertEquals("11000.5", expanded.getCells().get("5,3").getText());
        assertEquals("合计", expanded.getCells().get("6,2").getText());
        assertEquals("11033.5", expanded.getCells().get("6,3").getText());
        assertEquals("3", expanded.getCells().get("8,0").getText());
        assertEquals("11033.5", expanded.getCells().get("8,3").getText());
        assertTrue(expanded.getCells().get("6,3").getStyle().getBold());
    }

    @Test
    void expandsToTheRight() {
        ReportTemplate template = blank(2, 3);
        template.getCells().put("0,2", cell("尾", null));
        template.getCells().put("1,1", binding("staff", "name", "right", null));
        ReportTemplate expanded = expander.expand(template, Map.of("staff", List.of(
                row("甲", 1, "研发"),
                row("乙", 2, "销售")
        )));
        assertEquals(4, expanded.getColCount());
        assertEquals("甲", expanded.getCells().get("1,1").getText());
        assertEquals("乙", expanded.getCells().get("1,2").getText());
        assertEquals("尾", expanded.getCells().get("0,3").getText());
    }

    @Test
    void groupsTwoLevelsAndEvaluatesMoreFormulas() {
        ReportTemplate template = blank(4, 4);
        template.getCells().put("1,0", binding("staff", "dept", "down", null));
        template.getCells().put("1,1", binding("staff", "name", "down", null));
        template.getCells().put("1,2", cell("=IF(staff.salary_money>=1000,高,低)", null));
        template.getCells().put("1,3", binding("staff", "salary_money", "down", null));
        template.getCells().put("3,3", cell("=AVG(staff.salary_money)", null));
        ReportGroup group = new ReportGroup();
        group.setFields(List.of("dept", "name"));
        template.setGroup(group);
        ReportTemplate expanded = expander.expand(template, Map.of("staff", List.of(
                row("小红", new BigDecimal("33"), "研发"),
                row("孙亦菲", new BigDecimal("6000"), "研发")
        )));
        assertEquals("低", expanded.getCells().get("1,2").getText());
        assertEquals("高", expanded.getCells().get("3,2").getText());
        assertEquals("小计", expanded.getCells().get("2,1").getText());
        assertEquals("小计", expanded.getCells().get("5,0").getText());
        assertEquals("3016.5", expanded.getCells().get("8,3").getText());
    }

    @Test
    void translatesDictAndBuildsPivot() {
        ReportTemplate template = blank(4, 2);
        CellData name = binding("staff", "name", "down", null);
        name.setDict("gender");
        template.getCells().put("2,0", name);
        com.reportstudio.model.DataDict dict = new com.reportstudio.model.DataDict();
        dict.setName("gender");
        com.reportstudio.model.DictItem item = new com.reportstudio.model.DictItem();
        item.setValue("m");
        item.setLabel("男");
        dict.setItems(List.of(item));
        template.setDicts(List.of(dict));
        com.reportstudio.model.ReportPivot pivot = new com.reportstudio.model.ReportPivot();
        pivot.setDataset("staff");
        pivot.setRowField("dept");
        pivot.setColField("name");
        pivot.setValueField("salary_money");
        pivot.setRow(0);
        pivot.setCol(0);
        template.setPivot(pivot);
        ReportTemplate expanded = expander.expand(template, Map.of("staff", List.of(row("m", new BigDecimal("10"), "研发"))));
        assertEquals("男", expanded.getCells().get("2,0").getText());
        assertEquals("m", expanded.getCells().get("0,1").getText());
        assertEquals("研发", expanded.getCells().get("1,0").getText());
        assertEquals("10", expanded.getCells().get("1,1").getText());
    }

    @Test
    void groupsBothAxesOfAPivot() {
        ReportTemplate template = blank(4, 4);
        com.reportstudio.model.ReportPivot pivot = new com.reportstudio.model.ReportPivot();
        pivot.setDataset("sales");
        pivot.setRowFields(List.of("region", "city"));
        pivot.setColFields(List.of("year", "quarter"));
        pivot.setValueField("amount");
        pivot.setRow(0);
        pivot.setCol(0);
        template.setPivot(pivot);
        ReportTemplate expanded = expander.expand(template, Map.of("sales", List.of(
                sale("华东", "上海", "2024", "Q1", "10"),
                sale("华东", "上海", "2024", "Q2", "20"),
                sale("华东", "杭州", "2024", "Q1", "5"),
                sale("华南", "广州", "2024", "Q1", "7")
        )));
        assertEquals("2024", expanded.getCells().get("0,2").getText());
        assertEquals("Q1", expanded.getCells().get("1,2").getText());
        assertEquals("小计", expanded.getCells().get("1,4").getText());
        assertEquals("合计", expanded.getCells().get("0,5").getText());
        assertEquals("华东", expanded.getCells().get("2,0").getText());
        assertEquals("上海", expanded.getCells().get("2,1").getText());
        assertEquals("小计", expanded.getCells().get("4,1").getText());
        assertEquals("合计", expanded.getCells().get("7,0").getText());
        assertEquals("10", expanded.getCells().get("2,2").getText());
        assertEquals("30", expanded.getCells().get("2,4").getText());
        assertEquals("15", expanded.getCells().get("4,2").getText());
        assertEquals("42", expanded.getCells().get("7,5").getText());
        assertTrue(expanded.getMerges().stream().anyMatch(merge ->
                merge.getR() == 0 && merge.getC() == 2 && merge.getColSpan() == 3));
        assertTrue(expanded.getMerges().stream().anyMatch(merge ->
                merge.getR() == 2 && merge.getC() == 0 && merge.getRowSpan() == 3));
    }

    @Test
    void linksMasterAndDetail() {
        ReportTemplate template = blank(4, 2);
        template.getCells().put("1,0", binding("orders", "name", "down", null));
        template.getCells().put("2,0", binding("lines", "item", "down", null));
        template.getCells().put("3,0", cell("尾", null));
        com.reportstudio.model.ReportLink link = new com.reportstudio.model.ReportLink();
        link.setMasterDataset("orders");
        link.setMasterField("id");
        link.setDetailDataset("lines");
        link.setDetailField("orderId");
        template.setLink(link);
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("id", "1");
        order.put("name", "甲");
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("orderId", "1");
        line.put("item", "笔");
        ReportTemplate expanded = expander.expand(template, Map.of(
                "orders", List.of(order),
                "lines", List.of(line)
        ));
        assertEquals("甲", expanded.getCells().get("1,0").getText());
        assertEquals("笔", expanded.getCells().get("2,0").getText());
        assertEquals("尾", expanded.getCells().get("3,0").getText());
    }

    @Test
    void keepsOneBlankRowWhenDatasetIsEmpty() {
        ReportTemplate template = blank(3, 1);
        template.getCells().put("1,0", binding("staff", "name", "down", null));
        ReportTemplate expanded = expander.expand(template, Map.of("staff", List.of()));
        assertEquals(3, expanded.getRowCount());
        assertEquals("", expanded.getCells().get("1,0").getText());
    }

    @Test
    void rejectsTwoDetailBands() {
        ReportTemplate template = blank(4, 1);
        template.getCells().put("1,0", binding("staff", "name", "down", null));
        template.getCells().put("3,0", binding("staff", "name", "down", null));
        assertThrows(IllegalArgumentException.class, () -> expander.expand(template, Map.of("staff", List.of(row("a", 1, "x")))));
    }

    private static ReportTemplate blank(int rows, int cols) {
        ReportTemplate template = new ReportTemplate();
        template.setRowCount(rows);
        template.setColCount(cols);
        template.setColWidths(new ArrayList<>());
        template.setRowHeights(new ArrayList<>());
        for (int i = 0; i < cols; i++) {
            template.getColWidths().add(100);
        }
        for (int i = 0; i < rows; i++) {
            template.getRowHeights().add(28);
        }
        template.setMerges(new ArrayList<>());
        template.setCells(new LinkedHashMap<>());
        return template;
    }

    private static CellData cell(String text, CellStyle style) {
        CellData cell = new CellData();
        cell.setText(text);
        cell.setStyle(style);
        return cell;
    }

    private static CellData binding(String dataset, String field, String expand, CellStyle style) {
        CellBinding binding = new CellBinding();
        binding.setDataset(dataset);
        binding.setField(field);
        binding.setExpand(expand);
        CellData cell = new CellData();
        cell.setBinding(binding);
        cell.setStyle(style);
        return cell;
    }

    private static CellStyle style() {
        CellStyle style = new CellStyle();
        style.setBold(true);
        style.setFontSize(18);
        style.setAlign("center");
        return style;
    }

    private static Map<String, Object> sale(String region, String city, String year, String quarter, String amount) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("region", region);
        row.put("city", city);
        row.put("year", year);
        row.put("quarter", quarter);
        row.put("amount", new BigDecimal(amount));
        return row;
    }

    private static Map<String, Object> row(String name, Object salary, String dept) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("salary_money", salary);
        row.put("dept", dept);
        return row;
    }
}
