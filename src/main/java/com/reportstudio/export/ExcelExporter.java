package com.reportstudio.export;

import com.reportstudio.model.CellData;
import com.reportstudio.model.CellStyle;
import com.reportstudio.model.ChartView;
import com.reportstudio.model.MergeRegion;
import com.reportstudio.model.ReportTemplate;
import com.reportstudio.template.TemplateValidator;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xddf.usermodel.chart.AxisCrosses;
import org.apache.poi.xddf.usermodel.chart.AxisPosition;
import org.apache.poi.xddf.usermodel.chart.BarDirection;
import org.apache.poi.xddf.usermodel.chart.ChartTypes;
import org.apache.poi.xddf.usermodel.chart.LegendPosition;
import org.apache.poi.xddf.usermodel.chart.XDDFBarChartData;
import org.apache.poi.xddf.usermodel.chart.XDDFCategoryAxis;
import org.apache.poi.xddf.usermodel.chart.XDDFChartData;
import org.apache.poi.xddf.usermodel.chart.XDDFDataSourcesFactory;
import org.apache.poi.xddf.usermodel.chart.XDDFValueAxis;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFChart;
import org.apache.poi.xssf.usermodel.XSSFClientAnchor;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFDrawing;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Component;

@Component
public class ExcelExporter {
    public byte[] export(String sheetName, ReportTemplate template) {
        return export(sheetName, template, List.of());
    }

    public byte[] export(String sheetName, ReportTemplate template, List<ChartView> charts) {
        TemplateValidator.validate(template);
        try (XSSFWorkbook book = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Map<StyleKey, XSSFCellStyle> styles = new HashMap<>();
            var sheet = book.createSheet(safeSheetName(sheetName));
            for (int c = 0; c < template.getColCount(); c++) {
                int width = template.getColWidths().get(c);
                int poiWidth = (int) Math.round(width / 7.0 * 256);
                sheet.setColumnWidth(c, Math.max(8 * 256, Math.min(255 * 256, poiWidth)));
            }
            for (int r = 0; r < template.getRowCount(); r++) {
                var row = sheet.createRow(r);
                row.setHeightInPoints(template.getRowHeights().get(r) * 0.75f);
            }
            for (Map.Entry<String, CellData> entry : template.getCells().entrySet()) {
                int[] rc = TemplateValidator.parseKey(entry.getKey());
                if (rc == null) {
                    continue;
                }
                CellData data = entry.getValue();
                String text = data.getText() == null ? "" : data.getText();
                if (text.isEmpty() && !styled(data.getStyle())) {
                    continue;
                }
                var cell = sheet.getRow(rc[0]).createCell(rc[1]);
                cell.setCellValue(text);
                cell.setCellStyle(style(book, styles, data.getStyle()));
            }
            for (MergeRegion merge : template.getMerges()) {
                if (merge.getRowSpan() == 1 && merge.getColSpan() == 1) {
                    continue;
                }
                sheet.addMergedRegion(new CellRangeAddress(
                        merge.getR(),
                        merge.getR() + merge.getRowSpan() - 1,
                        merge.getC(),
                        merge.getC() + merge.getColSpan() - 1));
            }
            addCharts(book, charts);
            if (template.getFreezeRows() > 0 || template.getFreezeCols() > 0) {
                sheet.createFreezePane(Math.max(0, template.getFreezeCols()), Math.max(0, template.getFreezeRows()));
            }
            book.write(out);
            return out.toByteArray();
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("导出 Excel 失败", ex);
        }
    }

    private void addCharts(XSSFWorkbook book, List<ChartView> charts) {
        if (charts == null || charts.stream().noneMatch(this::hasPoints)) {
            return;
        }
        XSSFSheet data = book.createSheet(uniqueSheet(book, "图表数据"));
        XSSFSheet view = book.createSheet(uniqueSheet(book, "图表"));
        XSSFDrawing drawing = view.createDrawingPatriarch();
        int cursor = 0;
        int plot = 0;
        for (ChartView chart : charts) {
            if (!hasPoints(chart)) {
                continue;
            }
            int count = Math.min(chart.categories().size(), chart.values().size());
            var titleRow = data.createRow(cursor++);
            titleRow.createCell(0).setCellValue(chart.title() == null ? "" : chart.title());
            int start = cursor;
            for (int i = 0; i < count; i++) {
                var row = data.createRow(cursor++);
                row.createCell(0).setCellValue(chart.categories().get(i));
                row.createCell(1).setCellValue(chart.values().get(i));
            }
            int end = cursor - 1;
            XSSFClientAnchor anchor = drawing.createAnchor(0, 0, 0, 0, 0, plot * 16, 12, plot * 16 + 15);
            XSSFChart xssfChart = drawing.createChart(anchor);
            xssfChart.setTitleText(chart.title() == null ? "" : chart.title());
            xssfChart.setTitleOverlay(false);
            xssfChart.getOrAddLegend().setPosition(LegendPosition.BOTTOM);
            var categories = XDDFDataSourcesFactory.fromStringCellRange(data, new CellRangeAddress(start, end, 0, 0));
            var values = XDDFDataSourcesFactory.fromNumericCellRange(data, new CellRangeAddress(start, end, 1, 1));
            XDDFChartData plotData;
            if ("pie".equals(chart.type())) {
                plotData = xssfChart.createData(ChartTypes.PIE, null, null);
            } else {
                XDDFCategoryAxis bottom = xssfChart.createCategoryAxis(AxisPosition.BOTTOM);
                XDDFValueAxis left = xssfChart.createValueAxis(AxisPosition.LEFT);
                left.setCrosses(AxisCrosses.AUTO_ZERO);
                ChartTypes type = "line".equals(chart.type()) ? ChartTypes.LINE : ChartTypes.BAR;
                plotData = xssfChart.createData(type, bottom, left);
                if (plotData instanceof XDDFBarChartData bar) {
                    bar.setBarDirection(BarDirection.COL);
                }
            }
            plotData.addSeries(categories, values).setTitle(chart.title(), null);
            xssfChart.plot(plotData);
            cursor++;
            plot++;
        }
    }

    private boolean hasPoints(ChartView chart) {
        return chart != null && chart.categories() != null && chart.values() != null && !chart.categories().isEmpty() && !chart.values().isEmpty();
    }

    private static String uniqueSheet(XSSFWorkbook book, String name) {
        String candidate = name;
        int suffix = 2;
        while (book.getSheet(candidate) != null) {
            candidate = name + suffix++;
        }
        return candidate;
    }

    private XSSFCellStyle style(XSSFWorkbook workbook, Map<StyleKey, XSSFCellStyle> styles, CellStyle source) {
        StyleKey key = StyleKey.from(source);
        XSSFCellStyle cached = styles.get(key);
        if (cached != null) {
            return cached;
        }
        XSSFCellStyle style = workbook.createCellStyle();
        XSSFFont font = workbook.createFont();
        font.setFontName("Microsoft YaHei");
        font.setBold(key.bold());
        font.setFontHeightInPoints((short) key.fontSize());
        XSSFColor color = color(key.color());
        if (color != null) {
            font.setColor(color);
        }
        style.setFont(font);
        style.setAlignment(switch (key.align()) {
            case "center" -> HorizontalAlignment.CENTER;
            case "right" -> HorizontalAlignment.RIGHT;
            default -> HorizontalAlignment.LEFT;
        });
        style.setVerticalAlignment(switch (key.valign()) {
            case "top" -> VerticalAlignment.TOP;
            case "bottom" -> VerticalAlignment.BOTTOM;
            default -> VerticalAlignment.CENTER;
        });
        style.setWrapText(key.wrap());
        if (!key.background().isEmpty()) {
            XSSFColor fill = color(key.background());
            if (fill != null) {
                style.setFillForegroundColor(fill);
                style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            }
        }
        if (key.border()) {
            style.setBorderTop(BorderStyle.THIN);
            style.setBorderRight(BorderStyle.THIN);
            style.setBorderBottom(BorderStyle.THIN);
            style.setBorderLeft(BorderStyle.THIN);
        }
        styles.put(key, style);
        return style;
    }

    private static boolean styled(CellStyle style) {
        if (style == null) {
            return false;
        }
        return Boolean.TRUE.equals(style.getBold())
                || Boolean.TRUE.equals(style.getBorder())
                || (style.getFontSize() != null && style.getFontSize() != 12)
                || (style.getAlign() != null && !style.getAlign().isBlank() && !"left".equals(style.getAlign()))
                || (style.getBackground() != null && !style.getBackground().isBlank())
                || (style.getColor() != null && !style.getColor().isBlank() && !"#111827".equalsIgnoreCase(style.getColor()))
                || Boolean.TRUE.equals(style.getWrap())
                || (style.getValign() != null && !style.getValign().isBlank() && !"middle".equals(style.getValign()));
    }

    private static XSSFColor color(String hex) {
        if (hex == null) {
            return null;
        }
        String value = hex.startsWith("#") ? hex.substring(1) : hex;
        if (value.length() != 6) {
            return null;
        }
        try {
            int r = Integer.parseInt(value.substring(0, 2), 16);
            int g = Integer.parseInt(value.substring(2, 4), 16);
            int b = Integer.parseInt(value.substring(4, 6), 16);
            return new XSSFColor(new byte[]{(byte) r, (byte) g, (byte) b}, null);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String safeSheetName(String name) {
        String cleaned = name == null ? "" : name.replaceAll("[\\\\/?*\\[\\]:]", " ").trim();
        if (cleaned.isEmpty()) {
            cleaned = "报表";
        }
        return cleaned.length() > 31 ? cleaned.substring(0, 31) : cleaned;
    }

    private record StyleKey(boolean bold, int fontSize, String align, String color, String background, boolean border,
                            boolean wrap, String valign) {
        static StyleKey from(CellStyle style) {
            boolean bold = style != null && Boolean.TRUE.equals(style.getBold());
            int fontSize = style != null && style.getFontSize() != null ? style.getFontSize() : 12;
            String align = style != null && style.getAlign() != null ? style.getAlign() : "left";
            String color = style != null && style.getColor() != null && !style.getColor().isBlank()
                    ? style.getColor().toLowerCase(Locale.ROOT) : "#111827";
            String background = style != null && style.getBackground() != null ? style.getBackground().toLowerCase(Locale.ROOT) : "";
            boolean border = style != null && Boolean.TRUE.equals(style.getBorder());
            boolean wrap = style != null && Boolean.TRUE.equals(style.getWrap());
            String valign = style != null && style.getValign() != null ? style.getValign() : "middle";
            return new StyleKey(bold, fontSize, align, color, background, border, wrap, valign);
        }
    }
}
