package com.reportstudio.template;

import com.reportstudio.model.CellData;
import com.reportstudio.model.CellStyle;
import com.reportstudio.model.MergeRegion;
import com.reportstudio.model.ReportPivot;
import com.reportstudio.model.ReportTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

final class PivotExpander {
    ReportTemplate overlay(ReportTemplate source, Map<String, List<Map<String, Object>>> datasets, ReportPivot pivot) {
        List<String> rowFields = axis(pivot.getRowFields(), pivot.getRowField());
        List<String> colFields = axis(pivot.getColFields(), pivot.getColField());
        List<Map<String, Object>> rows = datasets == null ? List.of() : datasets.getOrDefault(pivot.getDataset(), List.of());
        boolean rowSummary = rowFields.size() > 1;
        boolean colSummary = colFields.size() > 1;
        List<AxisSlot> rowSlots = slots(rows, rowFields, rowSummary);
        List<AxisSlot> colSlots = slots(rows, colFields, colSummary);
        int headerRows = colFields.size();
        int stubCols = rowFields.size();
        int needCols = pivot.getCol() + stubCols + colSlots.size();
        int needRows = pivot.getRow() + headerRows + rowSlots.size();
        if (needCols > TemplateValidator.MAX_COLS || needRows > TemplateValidator.MAX_ROWS) {
            throw new IllegalArgumentException("交叉表超出表格上限");
        }
        int rowCount = Math.max(source.getRowCount(), needRows);
        int colCount = Math.max(source.getColCount(), needCols);
        ReportTemplate out = new ReportTemplate();
        out.setRowCount(rowCount);
        out.setColCount(colCount);
        out.setColWidths(grow(source.getColWidths(), colCount, 96));
        out.setRowHeights(grow(source.getRowHeights(), rowCount, 28));
        List<MergeRegion> merges = keptMerges(source, pivot, colSlots.size() + stubCols - 1, rowSlots.size() + headerRows - 1);
        out.setCells(new LinkedHashMap<>(source.getCells()));
        out.setFreezeRows(source.getFreezeRows());
        out.setFreezeCols(source.getFreezeCols());
        writeColumnHeaders(out, merges, pivot, colFields, colSlots);
        writeRowHeaders(out, merges, pivot, rowFields, rowSlots, headerRows);
        int dataRow = pivot.getRow() + headerRows;
        for (AxisSlot rowSlot : rowSlots) {
            int dataCol = pivot.getCol() + stubCols;
            for (AxisSlot colSlot : colSlots) {
                boolean total = rowSlot.total() || colSlot.total();
                boolean subtotal = !total && (rowSlot.subtotal() || colSlot.subtotal());
                put(out, dataRow, dataCol, sum(rows, rowFields, rowSlot, colFields, colSlot, pivot.getValueField()),
                        style(false, subtotal, total));
                dataCol++;
            }
            dataRow++;
        }
        out.setMerges(merges);
        return out;
    }

    private static void writeColumnHeaders(ReportTemplate out, List<MergeRegion> merges, ReportPivot pivot,
                                           List<String> colFields, List<AxisSlot> colSlots) {
        int headerRow = pivot.getRow();
        int column = pivot.getCol() + axis(pivot.getRowFields(), pivot.getRowField()).size();
        if (colFields.size() == 1) {
            put(out, headerRow, pivot.getCol(), pivot.getRowField(), style(true, false, false));
            for (AxisSlot slot : colSlots) {
                put(out, headerRow, column++, slot.keys().get(0), style(true, false, false));
            }
            return;
        }
        for (int i = 0; i < colSlots.size(); i++) {
            AxisSlot slot = colSlots.get(i);
            if (slot.total()) {
                put(out, headerRow, column, "合计", style(true, false, true));
                merges.add(new MergeRegion(headerRow, column, colFields.size(), 1));
            } else if (slot.subtotal()) {
                put(out, headerRow + 1, column, "小计", style(true, true, false));
            } else {
                put(out, headerRow + 1, column, slot.keys().get(1), style(true, false, false));
                if (startsGroup(colSlots, i)) {
                    int span = groupSpan(colSlots, i);
                    put(out, headerRow, column, slot.keys().get(0), style(true, false, false));
                    if (span > 1) {
                        merges.add(new MergeRegion(headerRow, column, 1, span));
                    }
                }
            }
            column++;
        }
    }

    private static void writeRowHeaders(ReportTemplate out, List<MergeRegion> merges, ReportPivot pivot,
                                        List<String> rowFields, List<AxisSlot> rowSlots, int headerRows) {
        int origin = pivot.getRow() + headerRows;
        if (rowFields.size() == 1) {
            put(out, pivot.getRow() + headerRows - 1, pivot.getCol(), label(pivot.getRowLabels(), rowFields, 0), style(true, false, false));
            int rowIndex = origin;
            for (AxisSlot slot : rowSlots) {
                put(out, rowIndex++, pivot.getCol(), slot.keys().get(0), null);
            }
            return;
        }
        for (int field = 0; field < rowFields.size(); field++) {
            put(out, pivot.getRow() + headerRows - 1, pivot.getCol() + field, label(pivot.getRowLabels(), rowFields, field), style(true, false, false));
        }
        for (int i = 0; i < rowSlots.size(); i++) {
            AxisSlot slot = rowSlots.get(i);
            int row = origin + i;
            if (slot.total()) {
                put(out, row, pivot.getCol(), "合计", style(true, false, true));
                if (rowFields.size() > 1) {
                    merges.add(new MergeRegion(row, pivot.getCol(), 1, rowFields.size()));
                }
            } else if (slot.subtotal()) {
                put(out, row, pivot.getCol() + 1, "小计", style(true, true, false));
            } else {
                put(out, row, pivot.getCol() + 1, slot.keys().get(1), null);
                if (startsGroup(rowSlots, i)) {
                    int span = detailSpan(rowSlots, i);
                    put(out, row, pivot.getCol(), slot.keys().get(0), style(true, false, false));
                    if (span > 1) {
                        merges.add(new MergeRegion(row, pivot.getCol(), span, 1));
                    }
                }
            }
        }
    }

    private static boolean startsGroup(List<AxisSlot> slots, int index) {
        if (index == 0) {
            return true;
        }
        AxisSlot previous = slots.get(index - 1);
        AxisSlot current = slots.get(index);
        return previous.subtotal() || previous.total() || !current.keys().get(0).equals(previous.keys().get(0));
    }

    private static int groupSpan(List<AxisSlot> slots, int index) {
        String parent = slots.get(index).keys().get(0);
        int span = 1;
        for (int next = index + 1; next < slots.size(); next++) {
            AxisSlot slot = slots.get(next);
            if (slot.total() || slot.keys().isEmpty() || !parent.equals(slot.keys().get(0))) {
                break;
            }
            span++;
            if (slot.subtotal()) {
                break;
            }
        }
        return span;
    }

    private static int detailSpan(List<AxisSlot> slots, int index) {
        String parent = slots.get(index).keys().get(0);
        int span = 1;
        for (int next = index + 1; next < slots.size(); next++) {
            AxisSlot slot = slots.get(next);
            if (slot.total() || slot.keys().isEmpty() || !parent.equals(slot.keys().get(0))) {
                break;
            }
            span++;
            if (slot.subtotal()) {
                break;
            }
        }
        return span;
    }

    private static List<AxisSlot> slots(List<Map<String, Object>> rows, List<String> fields, boolean summary) {
        if (!summary) {
            LinkedHashSet<String> keys = new LinkedHashSet<>();
            for (Map<String, Object> row : rows) {
                keys.add(TemplateExpander.format(row.get(fields.get(0))));
            }
            List<AxisSlot> slots = new ArrayList<>();
            for (String key : keys) {
                slots.add(new AxisSlot(List.of(key), false, false));
            }
            return slots;
        }
        LinkedHashMap<String, LinkedHashSet<String>> groups = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String parent = TemplateExpander.format(row.get(fields.get(0)));
            String child = TemplateExpander.format(row.get(fields.get(1)));
            groups.computeIfAbsent(parent, key -> new LinkedHashSet<>()).add(child);
        }
        List<AxisSlot> slots = new ArrayList<>();
        for (Map.Entry<String, LinkedHashSet<String>> group : groups.entrySet()) {
            for (String child : group.getValue()) {
                slots.add(new AxisSlot(List.of(group.getKey(), child), false, false));
            }
            slots.add(new AxisSlot(List.of(group.getKey()), true, false));
        }
        slots.add(new AxisSlot(List.of(), false, true));
        return slots;
    }

    private static String sum(List<Map<String, Object>> rows, List<String> rowFields, AxisSlot rowSlot,
                              List<String> colFields, AxisSlot colSlot, String valueField) {
        BigDecimal total = BigDecimal.ZERO;
        boolean any = false;
        for (Map<String, Object> row : rows) {
            if (!matches(row, rowFields, rowSlot) || !matches(row, colFields, colSlot)) {
                continue;
            }
            Object raw = row.get(valueField);
            if (raw == null || String.valueOf(raw).isBlank()) {
                continue;
            }
            BigDecimal number = CellFormula.decimal(raw);
            if (number == null) {
                return "";
            }
            any = true;
            total = total.add(number);
        }
        return any ? TemplateExpander.format(total) : "";
    }

    private static boolean matches(Map<String, Object> row, List<String> fields, AxisSlot slot) {
        if (slot.total()) {
            return true;
        }
        for (int i = 0; i < slot.keys().size(); i++) {
            if (!slot.keys().get(i).equals(TemplateExpander.format(row.get(fields.get(i))))) {
                return false;
            }
        }
        return true;
    }

    private static String label(List<String> labels, List<String> fields, int index) {
        if (labels != null && index < labels.size() && labels.get(index) != null && !labels.get(index).isBlank()) {
            return labels.get(index).trim();
        }
        return fields.get(index);
    }

    private static List<String> axis(List<String> many, String single) {
        List<String> fields = new ArrayList<>();
        if (many != null) {
            for (String field : many) {
                if (field != null && !field.isBlank() && !fields.contains(field.trim())) {
                    fields.add(field.trim());
                }
            }
        }
        if (fields.isEmpty() && single != null && !single.isBlank()) {
            fields.add(single.trim());
        }
        return fields.size() > 2 ? fields.subList(0, 2) : fields;
    }

    private static void put(ReportTemplate template, int row, int column, String text, CellStyle style) {
        CellData cell = new CellData();
        cell.setText(text);
        cell.setStyle(style);
        template.getCells().put(row + "," + column, cell);
    }

    private static CellStyle style(boolean header, boolean subtotal, boolean total) {
        if (!header && !subtotal && !total) {
            return null;
        }
        CellStyle style = new CellStyle();
        style.setBold(true);
        style.setAlign("center");
        if (total) {
            style.setBackground("#dbeafe");
        } else if (subtotal) {
            style.setBackground("#f1f5f9");
        } else if (header) {
            style.setBackground("#f8fafc");
        }
        return style;
    }

    private static List<MergeRegion> keptMerges(ReportTemplate source, ReportPivot pivot, int cols, int rows) {
        int r2 = pivot.getRow() + rows;
        int c2 = pivot.getCol() + cols;
        List<MergeRegion> merges = new ArrayList<>();
        if (source.getMerges() == null) {
            return merges;
        }
        for (MergeRegion merge : source.getMerges()) {
            int endR = merge.getR() + merge.getRowSpan() - 1;
            int endC = merge.getC() + merge.getColSpan() - 1;
            boolean outside = endR < pivot.getRow() || merge.getR() > r2 || endC < pivot.getCol() || merge.getC() > c2;
            if (outside && !(merge.getRowSpan() == 1 && merge.getColSpan() == 1)) {
                merges.add(merge.copy());
            }
        }
        return merges;
    }

    private static List<Integer> grow(List<Integer> source, int count, int fallback) {
        List<Integer> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            values.add(source != null && i < source.size() && source.get(i) != null ? source.get(i) : fallback);
        }
        return values;
    }

    private record AxisSlot(List<String> keys, boolean subtotal, boolean total) {
    }
}
