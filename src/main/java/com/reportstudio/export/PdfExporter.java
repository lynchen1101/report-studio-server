package com.reportstudio.export;

import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import com.reportstudio.model.CellData;
import com.reportstudio.model.CellStyle;
import com.reportstudio.model.ChartView;
import com.reportstudio.model.MergeRegion;
import com.reportstudio.model.ReportTemplate;
import com.reportstudio.template.TemplateValidator;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Component
public class PdfExporter {
    public byte[] export(String title, ReportTemplate template, List<ChartView> charts) {
        TemplateValidator.validate(template);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document document = new Document(PageSize.A4.rotate(), 24, 24, 28, 28);
        try {
            PdfWriter.getInstance(document, out);
            document.open();
            BaseFont base = loadFont();
            Font titleFont = new Font(base, 16, Font.BOLD, Color.BLACK);
            Font sectionFont = new Font(base, 12, Font.BOLD, Color.BLACK);
            Paragraph heading = new Paragraph(title == null || title.isBlank() ? "报表" : title, titleFont);
            heading.setAlignment(Element.ALIGN_CENTER);
            heading.setSpacingAfter(10);
            document.add(heading);
            document.add(grid(template, base));
            if (charts != null) {
                for (ChartView chart : charts) {
                    document.add(new Paragraph(" "));
                    String label = switch (chart.type() == null ? "" : chart.type()) {
                        case "line" -> "折线图";
                        case "pie" -> "饼图";
                        default -> "柱状图";
                    };
                    document.add(new Paragraph((chart.title() == null ? "图表" : chart.title()) + "（" + label + "）", sectionFont));
                    document.add(chartTable(chart, base));
                }
            }
            document.close();
            return out.toByteArray();
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("导出 PDF 失败", ex);
        } finally {
            if (document.isOpen()) {
                document.close();
            }
        }
    }

    private PdfPTable grid(ReportTemplate template, BaseFont base) throws Exception {
        PdfPTable table = new PdfPTable(template.getColCount());
        table.setWidthPercentage(100);
        float[] widths = new float[template.getColCount()];
        for (int c = 0; c < widths.length; c++) {
            widths[c] = template.getColWidths().get(c);
        }
        table.setWidths(widths);
        Set<String> covered = covered(template);
        for (int r = 0; r < template.getRowCount(); r++) {
            for (int c = 0; c < template.getColCount(); c++) {
                if (covered.contains(r + "," + c)) {
                    continue;
                }
                CellData data = template.getCells().get(r + "," + c);
                CellStyle style = data == null ? null : data.getStyle();
                String text = data == null || data.getText() == null ? "" : data.getText();
                PdfPCell cell = new PdfPCell(new Phrase(text, font(base, style)));
                cell.setPadding(4);
                cell.setVerticalAlignment(Element.ALIGN_MIDDLE);
                cell.setMinimumHeight(16);
                MergeRegion merge = origin(template, r, c);
                if (merge != null && merge.getColSpan() > 1) {
                    cell.setColspan(merge.getColSpan());
                }
                if (merge != null && merge.getRowSpan() > 1) {
                    cell.setRowspan(merge.getRowSpan());
                }
                applyStyle(cell, style);
                table.addCell(cell);
            }
        }
        return table;
    }

    private PdfPTable chartTable(ChartView chart, BaseFont base) throws Exception {
        Font cellFont = new Font(base, 9, Font.NORMAL, Color.BLACK);
        Font headFont = new Font(base, 9, Font.BOLD, Color.BLACK);
        boolean bars = "bar".equals(chart.type());
        PdfPTable table = new PdfPTable(bars ? 3 : 2);
        table.setWidthPercentage(80);
        table.setSpacingBefore(6);
        table.setHorizontalAlignment(Element.ALIGN_LEFT);
        if (bars) {
            table.setWidths(new float[]{24, 16, 60});
        }
        table.addCell(head("分类", headFont));
        table.addCell(head("数值", headFont));
        if (bars) {
            table.addCell(head("比例", headFont));
        }
        if (chart.categories() == null || chart.categories().isEmpty()) {
            PdfPCell empty = new PdfPCell(new Phrase("没有数据", cellFont));
            empty.setColspan(bars ? 3 : 2);
            table.addCell(empty);
            return table;
        }
        double max = 1;
        for (Double value : chart.values()) {
            if (value != null) {
                max = Math.max(max, value);
            }
        }
        int count = Math.min(chart.categories().size(), chart.values().size());
        for (int i = 0; i < count; i++) {
            table.addCell(new PdfPCell(new Phrase(chart.categories().get(i), cellFont)));
            table.addCell(new PdfPCell(new Phrase(format(chart.values().get(i)), cellFont)));
            if (bars) {
                table.addCell(meter(chart.values().get(i) / max));
            }
        }
        return table;
    }

    private static PdfPCell meter(double ratio) throws Exception {
        float filled = (float) Math.max(0.01, Math.min(1, ratio));
        PdfPTable meter = new PdfPTable(2);
        meter.setWidths(new float[]{filled, Math.max(0.01f, 1f - filled)});
        PdfPCell fill = new PdfPCell();
        fill.setBackgroundColor(new Color(37, 99, 235));
        fill.setFixedHeight(8);
        fill.setBorder(PdfPCell.NO_BORDER);
        PdfPCell rest = new PdfPCell();
        rest.setFixedHeight(8);
        rest.setBorder(PdfPCell.NO_BORDER);
        meter.addCell(fill);
        meter.addCell(rest);
        PdfPCell wrap = new PdfPCell(meter);
        wrap.setPadding(2);
        wrap.setBorder(PdfPCell.NO_BORDER);
        return wrap;
    }

    private static PdfPCell head(String text, Font font) {
        PdfPCell cell = new PdfPCell(new Phrase(text, font));
        cell.setBackgroundColor(new Color(241, 245, 249));
        cell.setPadding(4);
        return cell;
    }

    private static void applyStyle(PdfPCell cell, CellStyle style) {
        String align = style == null ? null : style.getAlign();
        if ("center".equals(align)) {
            cell.setHorizontalAlignment(Element.ALIGN_CENTER);
        } else if ("right".equals(align)) {
            cell.setHorizontalAlignment(Element.ALIGN_RIGHT);
        }
        String valign = style == null ? null : style.getValign();
        if ("top".equals(valign)) {
            cell.setVerticalAlignment(Element.ALIGN_TOP);
        } else if ("bottom".equals(valign)) {
            cell.setVerticalAlignment(Element.ALIGN_BOTTOM);
        } else {
            cell.setVerticalAlignment(Element.ALIGN_MIDDLE);
        }
        Color background = color(style == null ? null : style.getBackground());
        if (background != null) {
            cell.setBackgroundColor(background);
        }
        if (style != null && Boolean.TRUE.equals(style.getBorder())) {
            cell.setBorderWidth(0.8f);
        } else {
            cell.setBorderColor(new Color(226, 232, 240));
        }
    }

    private static Font font(BaseFont base, CellStyle style) {
        int size = style != null && style.getFontSize() != null ? Math.max(8, Math.min(style.getFontSize(), 24)) : 9;
        int weight = style != null && Boolean.TRUE.equals(style.getBold()) ? Font.BOLD : Font.NORMAL;
        Color ink = color(style == null ? null : style.getColor());
        return new Font(base, size, weight, ink == null ? Color.BLACK : ink);
    }

    private static Color color(String hex) {
        if (hex == null || hex.isBlank()) {
            return null;
        }
        String value = hex.startsWith("#") ? hex.substring(1) : hex;
        if (value.length() != 6) {
            return null;
        }
        try {
            return new Color(Integer.parseInt(value, 16));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Set<String> covered(ReportTemplate template) {
        Set<String> covered = new HashSet<>();
        for (MergeRegion merge : template.getMerges()) {
            for (int r = merge.getR(); r < merge.getR() + merge.getRowSpan(); r++) {
                for (int c = merge.getC(); c < merge.getC() + merge.getColSpan(); c++) {
                    if (r != merge.getR() || c != merge.getC()) {
                        covered.add(r + "," + c);
                    }
                }
            }
        }
        return covered;
    }

    private static MergeRegion origin(ReportTemplate template, int r, int c) {
        for (MergeRegion merge : template.getMerges()) {
            if (merge.getR() == r && merge.getC() == c && (merge.getRowSpan() > 1 || merge.getColSpan() > 1)) {
                return merge;
            }
        }
        return null;
    }

    private static String format(double value) {
        if (!Double.isFinite(value)) {
            return "0";
        }
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return String.valueOf((long) value);
        }
        String text = String.format(Locale.ROOT, "%.4f", value);
        return text.replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static BaseFont loadFont() {
        String[] candidates = {
                "C:/Windows/Fonts/msyh.ttc,0",
                "C:/Windows/Fonts/msyh.ttf",
                "C:/Windows/Fonts/simhei.ttf",
                "C:/Windows/Fonts/simsun.ttc,0",
                "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc,0",
                "/usr/share/fonts/wqy-microhei/wqy-microhei.ttc,0"
        };
        for (String path : candidates) {
            String file = path.contains(",") ? path.substring(0, path.indexOf(',')) : path;
            if (!new File(file).isFile()) {
                continue;
            }
            try {
                return BaseFont.createFont(path, BaseFont.IDENTITY_H, BaseFont.EMBEDDED);
            } catch (Exception ignored) {
                // try the next installed Chinese font
            }
        }
        try {
            return BaseFont.createFont(BaseFont.HELVETICA, BaseFont.WINANSI, BaseFont.NOT_EMBEDDED);
        } catch (Exception ex) {
            throw new IllegalStateException("找不到可用字体", ex);
        }
    }
}
