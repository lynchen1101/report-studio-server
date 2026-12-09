package com.reportstudio.template;

import com.reportstudio.model.CellBinding;
import com.reportstudio.model.CellData;
import com.reportstudio.model.CellStyle;
import com.reportstudio.model.MergeRegion;
import com.reportstudio.model.ReportGroup;
import com.reportstudio.model.ReportTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

@Component
public class TemplateExpander {

    public ReportTemplate expand(ReportTemplate source, Map<String, List<Map<String, Object>>> datasets) {
        TemplateValidator.validate(source);
        ReportTemplate widened = new HorizontalExpander().expand(source, datasets);
        ReportTemplate out = source.getLink() != null
                ? new MasterDetailExpander().expand(widened, datasets)
                : expandDown(widened, datasets);
        if (source.getPivot() != null) {
            out = new PivotExpander().overlay(out, datasets, source.getPivot());
        }
        out.setFreezeRows(source.getFreezeRows());
        out.setFreezeCols(source.getFreezeCols());
        return out;
    }

    private ReportTemplate expandDown(ReportTemplate source, Map<String, List<Map<String, Object>>> datasets) {
        TemplateValidator.validate(source);
        Integer band = findBand(source);
        List<Slot> slots = band == null ? List.of() : buildSlots(source, datasets, band);
        int copies = band == null ? 1 : slots.size();
        int insert = band == null ? 0 : copies - 1;

        ReportTemplate out = new ReportTemplate();
        out.setRowCount(source.getRowCount() + insert);
        out.setColCount(source.getColCount());
        out.setColWidths(new ArrayList<>(source.getColWidths()));
        out.setRowHeights(expandHeights(source, band, copies));
        out.setMerges(expandMerges(source, band, copies, insert));
        out.setCells(expandCells(source, datasets, band, slots, insert));
        return out;
    }

    private List<Slot> buildSlots(ReportTemplate source, Map<String, List<Map<String, Object>>> datasets, int band) {
        int max = 0;
        for (Map.Entry<String, CellData> entry : source.getCells().entrySet()) {
            int[] rc = TemplateValidator.parseKey(entry.getKey());
            if (rc == null || rc[0] != band || covered(source, rc[0], rc[1])) {
                continue;
            }
            CellBinding binding = entry.getValue().getBinding();
            if (binding != null && "down".equals(binding.getExpand())) {
                max = Math.max(max, rowsOf(datasets, binding.getDataset()).size());
            }
        }
        ReportGroup group = source.getGroup();
        List<String> fields = groupFields(group);
        if (fields.isEmpty() || max == 0) {
            int copies = Math.max(max, 1);
            List<Slot> slots = new ArrayList<>();
            for (int i = 0; i < copies; i++) {
                slots.add(Slot.detail(i, i + 1));
            }
            return slots;
        }
        String driver = groupDataset(source, band, fields.get(0));
        List<Map<String, Object>> rows = rowsOf(datasets, driver);
        List<Integer> all = new ArrayList<>();
        for (int i = 0; i < max; i++) {
            all.add(i);
        }
        List<Slot> slots = new ArrayList<>();
        int[] sequence = {1};
        appendLevel(slots, all, fields, 0, rows, group, sequence);
        if (group.showTotal()) {
            slots.add(Slot.summary(Slot.Kind.TOTAL, all, group.getTotalLabel(), fields.get(0)));
        }
        return slots;
    }

    private void appendLevel(List<Slot> slots,
                             List<Integer> indexes,
                             List<String> fields,
                             int level,
                             List<Map<String, Object>> rows,
                             ReportGroup group,
                             int[] sequence) {
        if (level >= fields.size()) {
            for (int index : indexes) {
                slots.add(Slot.detail(index, sequence[0]++));
            }
            return;
        }
        String field = fields.get(level);
        Map<String, List<Integer>> grouped = new LinkedHashMap<>();
        for (int index : indexes) {
            String key = index < rows.size() ? format(rows.get(index).get(field)) : "";
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(index);
        }
        for (List<Integer> groupIndexes : grouped.values()) {
            appendLevel(slots, groupIndexes, fields, level + 1, rows, group, sequence);
            if (group.showSubtotal()) {
                slots.add(Slot.summary(Slot.Kind.SUBTOTAL, groupIndexes, group.getSubtotalLabel(), field));
            }
        }
    }

    private List<String> groupFields(ReportGroup group) {
        if (group == null) {
            return List.of();
        }
        if (group.getFields() != null && !group.getFields().isEmpty()) {
            return group.getFields();
        }
        if (group.getField() != null && !group.getField().isBlank()) {
            return List.of(group.getField());
        }
        return List.of();
    }

    private String groupDataset(ReportTemplate source, int band, String field) {
        String fallback = null;
        for (Map.Entry<String, CellData> entry : source.getCells().entrySet()) {
            int[] rc = TemplateValidator.parseKey(entry.getKey());
            if (rc == null || rc[0] != band || covered(source, rc[0], rc[1])) {
                continue;
            }
            CellBinding binding = entry.getValue().getBinding();
            if (binding == null || !"down".equals(binding.getExpand())) {
                continue;
            }
            if (fallback == null) {
                fallback = binding.getDataset();
            }
            if (field.equals(binding.getField())) {
                return binding.getDataset();
            }
        }
        return fallback == null ? "" : fallback;
    }

    private Integer findBand(ReportTemplate source) {
        Integer band = null;
        for (Map.Entry<String, CellData> entry : source.getCells().entrySet()) {
            int[] rc = TemplateValidator.parseKey(entry.getKey());
            CellBinding binding = entry.getValue().getBinding();
            if (rc == null || binding == null || !"down".equals(binding.getExpand()) || covered(source, rc[0], rc[1])) {
                continue;
            }
            requireBinding(binding);
            if (band == null) {
                band = rc[0];
            } else if (band != rc[0]) {
                throw new IllegalArgumentException("只允许一个纵向明细带");
            }
        }
        return band;
    }

    private Map<String, CellData> expandCells(ReportTemplate source,
                                              Map<String, List<Map<String, Object>>> datasets,
                                              Integer band,
                                              List<Slot> slots,
                                              int insert) {
        Map<String, CellData> cells = new LinkedHashMap<>();
        for (Map.Entry<String, CellData> entry : source.getCells().entrySet()) {
            int[] rc = TemplateValidator.parseKey(entry.getKey());
            if (rc == null || covered(source, rc[0], rc[1])) {
                continue;
            }
            CellData cell = entry.getValue();
            if (band != null && rc[0] == band) {
                for (int i = 0; i < slots.size(); i++) {
                    cells.put((band + i) + "," + rc[1], render(source, cell, datasets, slots.get(i)));
                }
            } else {
                int row = band != null && rc[0] > band ? rc[0] + insert : rc[0];
                cells.put(row + "," + rc[1], renderStatic(source, cell, datasets, row + 1));
            }
        }
        if (band != null) {
            for (int i = 0; i < slots.size(); i++) {
                Slot slot = slots.get(i);
                if (slot.kind != Slot.Kind.DETAIL) {
                    ensureLabel(cells, band + i, source.getColCount(), slot);
                }
            }
        }
        return cells;
    }

    private CellData render(ReportTemplate template,
                            CellData source,
                            Map<String, List<Map<String, Object>>> datasets,
                            Slot slot) {
        CellData cell = copyShell(source);
        CellBinding binding = source.getBinding();
        if (binding != null) {
            requireBinding(binding);
            if (!"down".equals(binding.getExpand()) && !"value".equals(binding.getExpand())) {
                throw new IllegalArgumentException("未知的扩展方式");
            }
            if (slot.kind == Slot.Kind.DETAIL) {
                int rowIndex = "down".equals(binding.getExpand()) ? slot.index : 0;
                List<Map<String, Object>> rows = rowsOf(datasets, binding.getDataset());
                if (rowIndex < 0 || rowIndex >= rows.size()) {
                    cell.setText("");
                } else {
                    cell.setText(format(rows.get(rowIndex).get(binding.getField())));
                }
            } else if ("down".equals(binding.getExpand())
                    && slot.labelField != null
                    && slot.labelField.equals(binding.getField())) {
                cell.setText(slot.label);
            } else if ("down".equals(binding.getExpand())) {
                cell.setText(CellFormula.sum(rowsOf(datasets, binding.getDataset()), slot.indexes, binding.getField()));
            } else {
                cell.setText("");
            }
            if (slot.kind != Slot.Kind.DETAIL) {
                emphasize(cell, slot.kind);
            }
            return finish(template, source, cell);
        }
        String text = source.getText() == null ? "" : source.getText();
        if (CellFormula.isFormula(text)) {
            int rowNumber = slot.kind == Slot.Kind.DETAIL ? slot.sequence : 0;
            List<Integer> scope = slot.kind == Slot.Kind.DETAIL ? null : slot.indexes;
            Integer valueIndex = slot.kind == Slot.Kind.DETAIL ? slot.index : null;
            cell.setText(CellFormula.eval(text, datasets, scope, rowNumber, valueIndex));
        } else {
            cell.setText(text);
        }
        if (slot.kind != Slot.Kind.DETAIL) {
            emphasize(cell, slot.kind);
        }
        return finish(template, source, cell);
    }

    private CellData renderStatic(ReportTemplate template,
                                  CellData source,
                                  Map<String, List<Map<String, Object>>> datasets,
                                  int rowNumber) {
        CellData cell = copyShell(source);
        CellBinding binding = source.getBinding();
        if (binding != null) {
            requireBinding(binding);
            if (!"value".equals(binding.getExpand()) && !"down".equals(binding.getExpand())) {
                throw new IllegalArgumentException("未知的扩展方式");
            }
            List<Map<String, Object>> rows = rowsOf(datasets, binding.getDataset());
            if (rows.isEmpty()) {
                cell.setText("");
            } else {
                cell.setText(format(rows.get(0).get(binding.getField())));
            }
            return finish(template, source, cell);
        }
        String text = source.getText() == null ? "" : source.getText();
        cell.setText(CellFormula.isFormula(text) ? CellFormula.eval(text, datasets, null, rowNumber) : text);
        return finish(template, source, cell);
    }

    private CellData finish(ReportTemplate template, CellData source, CellData cell) {
        CellPresentation.apply(template, source, cell);
        return cell;
    }

    private static CellData copyShell(CellData source) {
        CellData cell = new CellData();
        if (source.getStyle() != null) {
            cell.setStyle(source.getStyle().copy());
        }
        return cell;
    }

    private static void emphasize(CellData cell, Slot.Kind kind) {
        CellStyle style = cell.getStyle() == null ? new CellStyle() : cell.getStyle();
        style.setBold(true);
        if (style.getBackground() == null || style.getBackground().isBlank()) {
            style.setBackground(kind == Slot.Kind.TOTAL ? "#dbeafe" : "#f1f5f9");
        }
        cell.setStyle(style);
    }

    private static void ensureLabel(Map<String, CellData> cells, int row, int cols, Slot slot) {
        CellData blank = null;
        for (int c = 0; c < cols; c++) {
            CellData cell = cells.get(row + "," + c);
            if (cell != null && slot.label.equals(cell.getText())) {
                return;
            }
            if (blank == null && (cell == null || cell.getText() == null || cell.getText().isBlank())) {
                blank = cell == null ? new CellData() : cell;
                if (cell == null) {
                    cells.put(row + "," + c, blank);
                }
            }
        }
        if (blank != null) {
            blank.setText(slot.label);
            emphasize(blank, slot.kind);
        }
    }

    private List<MergeRegion> expandMerges(ReportTemplate source, Integer band, int copies, int insert) {
        List<MergeRegion> merges = new ArrayList<>();
        for (MergeRegion merge : source.getMerges()) {
            if (merge.getRowSpan() == 1 && merge.getColSpan() == 1) {
                continue;
            }
            if (band == null || merge.getR() + merge.getRowSpan() - 1 < band) {
                merges.add(merge.copy());
            } else if (merge.getR() > band) {
                MergeRegion copy = merge.copy();
                copy.setR(merge.getR() + insert);
                merges.add(copy);
            } else if (merge.getR() == band && merge.getRowSpan() == 1) {
                for (int i = 0; i < copies; i++) {
                    MergeRegion copy = merge.copy();
                    copy.setR(band + i);
                    merges.add(copy);
                }
            } else {
                MergeRegion copy = merge.copy();
                copy.setRowSpan(merge.getRowSpan() + insert);
                merges.add(copy);
            }
        }
        return merges;
    }

    private List<Integer> expandHeights(ReportTemplate source, Integer band, int copies) {
        List<Integer> heights = new ArrayList<>();
        for (int r = 0; r < source.getRowCount(); r++) {
            int height = source.getRowHeights().get(r);
            if (band != null && r == band) {
                for (int i = 0; i < copies; i++) {
                    heights.add(height);
                }
            } else {
                heights.add(height);
            }
        }
        return heights;
    }

    private void requireBinding(CellBinding binding) {
        if (binding.getDataset() == null || binding.getDataset().isBlank()
                || binding.getField() == null || binding.getField().isBlank()) {
            throw new IllegalArgumentException("单元格绑定不完整");
        }
    }

    private List<Map<String, Object>> rowsOf(Map<String, List<Map<String, Object>>> datasets, String name) {
        List<Map<String, Object>> rows = datasets.get(name);
        return rows == null ? List.of() : rows;
    }

    private boolean covered(ReportTemplate template, int r, int c) {
        for (MergeRegion merge : template.getMerges()) {
            boolean inside = r >= merge.getR() && r < merge.getR() + merge.getRowSpan()
                    && c >= merge.getC() && c < merge.getC() + merge.getColSpan();
            if (inside && (r != merge.getR() || c != merge.getC())) {
                return true;
            }
        }
        return false;
    }

    static String format(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.stripTrailingZeros().toPlainString();
        }
        if (value instanceof Double || value instanceof Float) {
            return BigDecimal.valueOf(((Number) value).doubleValue()).stripTrailingZeros().toPlainString();
        }
        return String.valueOf(value);
    }

    private static final class Slot {
        enum Kind { DETAIL, SUBTOTAL, TOTAL }

        final Kind kind;
        final int index;
        final int sequence;
        final List<Integer> indexes;
        final String label;
        final String labelField;

        private Slot(Kind kind, int index, int sequence, List<Integer> indexes, String label, String labelField) {
            this.kind = kind;
            this.index = index;
            this.sequence = sequence;
            this.indexes = indexes;
            this.label = label;
            this.labelField = labelField;
        }

        static Slot detail(int index, int sequence) {
            return new Slot(Kind.DETAIL, index, sequence, List.of(index), "", null);
        }

        static Slot summary(Kind kind, List<Integer> indexes, String label, String labelField) {
            return new Slot(kind, -1, 0, List.copyOf(indexes), label == null ? "" : label, labelField);
        }
    }
}
