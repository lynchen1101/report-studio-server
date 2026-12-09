package com.reportstudio.export;

import com.reportstudio.model.ChartView;
import com.reportstudio.model.ReportChart;
import com.reportstudio.model.ReportTemplate;
import org.apache.poi.xssf.usermodel.XSSFDrawing;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportExtrasTest {

    @Test
    void chartSeriesReadsNumbers() {
        ReportChart chart = new ReportChart();
        chart.setTitle("工资");
        chart.setType("bar");
        chart.setDataset("staff");
        chart.setCategoryField("name");
        chart.setValueField("salary");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", "小红");
        row.put("salary", "1,200");
        Map<String, Object> blank = new LinkedHashMap<>();
        blank.put("name", "空");
        blank.put("salary", "");
        ChartView view = ChartView.from(chart, List.of(row, blank));
        assertEquals(List.of("小红", "空"), view.categories());
        assertEquals(List.of(1200d, 0d), view.values());
    }

    @Test
    void excelContainsChart() throws Exception {
        ChartView bar = new ChartView("工资", "bar", "staff", List.of("甲", "乙"), List.of(10d, 20d));
        ChartView pie = new ChartView("占比", "pie", "staff", List.of("甲", "乙"), List.of(10d, 20d));
        byte[] bytes = new ExcelExporter().export("人员名单", ReportTemplate.createDefault(), List.of(bar, pie));
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            XSSFSheet view = book.getSheet("图表");
            assertTrue(view != null);
            XSSFDrawing drawing = view.getDrawingPatriarch();
            assertEquals(2, drawing.getCharts().size());
        }
    }

    @Test
    void pdfStartsWithHeader() {
        ChartView chart = new ChartView("工资", "bar", "staff", List.of("甲"), List.of(12.5));
        byte[] bytes = new PdfExporter().export("人员名单", ReportTemplate.createDefault(), List.of(chart));
        assertTrue(bytes.length > 100);
        assertEquals("%PDF", new String(bytes, 0, 4, StandardCharsets.US_ASCII));
    }
}
