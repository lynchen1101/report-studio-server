package com.reportstudio.template;

import com.reportstudio.model.CellBinding;
import com.reportstudio.model.CellData;
import com.reportstudio.model.CellRule;
import com.reportstudio.model.CellStyle;
import com.reportstudio.model.DataDict;
import com.reportstudio.model.DictItem;
import com.reportstudio.model.MergeRegion;
import com.reportstudio.model.ReportChart;
import com.reportstudio.model.ReportGroup;
import com.reportstudio.model.ReportLink;
import com.reportstudio.model.ReportParam;
import com.reportstudio.model.ReportPivot;
import com.reportstudio.model.ReportTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class TemplateValidator {
    public static final int MAX_ROWS = 200;
    public static final int MAX_COLS = 120;

    private TemplateValidator() {
    }

    public static void validate(ReportTemplate template) {
        if (template == null) {
            throw new IllegalArgumentException("模板不能为空");
        }
        if (template.getRowCount() < 1 || template.getRowCount() > MAX_ROWS) {
            throw new IllegalArgumentException("行数需在 1 到 " + MAX_ROWS + " 之间");
        }
        if (template.getColCount() < 1 || template.getColCount() > MAX_COLS) {
            throw new IllegalArgumentException("列数需在 1 到 " + MAX_COLS + " 之间");
        }
        template.setColWidths(normalizeSizes(template.getColWidths(), template.getColCount(), 120, 48, 480));
        template.setRowHeights(normalizeSizes(template.getRowHeights(), template.getRowCount(), 28, 20, 200));
        if (template.getMerges() == null) {
            template.setMerges(new ArrayList<>());
        }
        if (template.getCells() == null) {
            template.setCells(new LinkedHashMap<>());
        }
        boolean[][] used = new boolean[template.getRowCount()][template.getColCount()];
        for (MergeRegion merge : template.getMerges()) {
            if (merge.getRowSpan() < 1 || merge.getColSpan() < 1) {
                throw new IllegalArgumentException("合并区域无效");
            }
            if (merge.getR() < 0 || merge.getC() < 0
                    || merge.getR() + merge.getRowSpan() > template.getRowCount()
                    || merge.getC() + merge.getColSpan() > template.getColCount()) {
                throw new IllegalArgumentException("合并区域超出表格");
            }
            for (int r = merge.getR(); r < merge.getR() + merge.getRowSpan(); r++) {
                for (int c = merge.getC(); c < merge.getC() + merge.getColSpan(); c++) {
                    if (used[r][c]) {
                        throw new IllegalArgumentException("合并区域重叠");
                    }
                    used[r][c] = true;
                }
            }
        }
        Map<String, CellData> kept = new LinkedHashMap<>();
        for (Map.Entry<String, CellData> entry : template.getCells().entrySet()) {
            int[] rc = parseKey(entry.getKey());
            if (rc == null || entry.getValue() == null) {
                continue;
            }
            if (rc[0] < 0 || rc[1] < 0 || rc[0] >= template.getRowCount() || rc[1] >= template.getColCount()) {
                continue;
            }
            kept.put(rc[0] + "," + rc[1], entry.getValue());
        }
        template.setCells(kept);
        for (CellData cell : kept.values()) {
            validateCell(template, cell);
        }
        validateParams(template);
        validateCharts(template);
        validateGroup(template);
        validateDicts(template);
        validatePivot(template);
        validateLink(template);
        template.setFreezeRows(clamp(template.getFreezeRows(), 0, Math.min(8, template.getRowCount())));
        template.setFreezeCols(clamp(template.getFreezeCols(), 0, Math.min(8, template.getColCount())));
    }

    private static void validateGroup(ReportTemplate template) {
        ReportGroup group = template.getGroup();
        if (group == null) {
            return;
        }
        List<String> fields = new ArrayList<>();
        if (group.getFields() != null) {
            for (String field : group.getFields()) {
                if (field != null && !field.isBlank()) {
                    fields.add(field.trim());
                }
            }
        }
        if (fields.isEmpty() && group.getField() != null && !group.getField().isBlank()) {
            fields.add(group.getField().trim());
        }
        if (fields.isEmpty()) {
            template.setGroup(null);
            return;
        }
        if (fields.size() > 3) {
            throw new IllegalArgumentException("分组最多 3 级");
        }
        for (String field : fields) {
            if (!field.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
                throw new IllegalArgumentException("分组字段无效");
            }
        }
        group.setFields(fields);
        group.setField(fields.get(0));
        group.setSubtotalLabel(label(group.getSubtotalLabel(), "小计"));
        group.setTotalLabel(label(group.getTotalLabel(), "合计"));
    }

    private static String label(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String trimmed = value.trim();
        return trimmed.length() > 32 ? trimmed.substring(0, 32) : trimmed;
    }

    private static void validateParams(ReportTemplate template) {
        if (template.getParams() == null) {
            template.setParams(new ArrayList<>());
        }
        if (template.getParams().size() > 20) {
            throw new IllegalArgumentException("查询参数最多 20 个");
        }
        Set<String> names = new HashSet<>();
        for (ReportParam param : template.getParams()) {
            if (param == null || param.getName() == null || !param.getName().matches("[A-Za-z_][A-Za-z0-9_]{0,31}")) {
                throw new IllegalArgumentException("参数名需以字母或下划线开头");
            }
            if (!names.add(param.getName())) {
                throw new IllegalArgumentException("参数名重复：" + param.getName());
            }
            if (param.getType() == null || !Set.of("text", "number", "date", "select", "range").contains(param.getType())) {
                param.setType("text");
            }
            if (param.getLabel() == null || param.getLabel().isBlank()) {
                param.setLabel(param.getName());
            } else if (param.getLabel().length() > 64) {
                param.setLabel(param.getLabel().substring(0, 64));
            }
            if (param.getDefaultValue() != null && param.getDefaultValue().length() > 128) {
                param.setDefaultValue(param.getDefaultValue().substring(0, 128));
            }
            if (param.getOptions() != null && param.getOptions().length() > 500) {
                param.setOptions(param.getOptions().substring(0, 500));
            }
        }
    }

    private static void validateCharts(ReportTemplate template) {
        if (template.getCharts() == null) {
            template.setCharts(new ArrayList<>());
        }
        if (template.getCharts().size() > 8) {
            throw new IllegalArgumentException("图表最多 8 个");
        }
        for (ReportChart chart : template.getCharts()) {
            if (chart == null || chart.getDataset() == null || !chart.getDataset().matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
                throw new IllegalArgumentException("图表数据集无效");
            }
            if (chart.getCategoryField() == null || chart.getCategoryField().isBlank()
                    || chart.getValueField() == null || chart.getValueField().isBlank()
                    || chart.getCategoryField().length() > 64 || chart.getValueField().length() > 64) {
                throw new IllegalArgumentException("图表需要分类字段和数值字段");
            }
            if (chart.getType() == null || !Set.of("bar", "line", "pie").contains(chart.getType())) {
                chart.setType("bar");
            }
            if (chart.getTitle() == null || chart.getTitle().isBlank()) {
                chart.setTitle(chart.getDataset());
            } else if (chart.getTitle().length() > 64) {
                chart.setTitle(chart.getTitle().substring(0, 64));
            }
        }
    }

    private static List<Integer> normalizeSizes(List<Integer> source, int count, int fallback, int min, int max) {
        List<Integer> sizes = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int value = fallback;
            if (source != null && i < source.size() && source.get(i) != null) {
                value = source.get(i);
            }
            sizes.add(Math.max(min, Math.min(max, value)));
        }
        return sizes;
    }

    private static void validateCell(ReportTemplate template, CellData cell) {
        CellBinding binding = cell.getBinding();
        if (binding != null && binding.getExpand() != null
                && !Set.of("value", "down", "right").contains(binding.getExpand())) {
            throw new IllegalArgumentException("未知的扩展方式");
        }
        if (cell.getKind() != null && !cell.getKind().isBlank()
                && !Set.of("text", "image", "qrcode", "barcode", "chart").contains(cell.getKind())) {
            cell.setKind(null);
        }
        if (cell.getDict() != null && !cell.getDict().isBlank() && !cell.getDict().matches("[A-Za-z_][A-Za-z0-9_]{0,31}")) {
            throw new IllegalArgumentException("字典名称无效");
        }
        CellStyle style = cell.getStyle();
        if (style != null) {
            if (style.getDecimals() != null && (style.getDecimals() < 0 || style.getDecimals() > 6)) {
                throw new IllegalArgumentException("小数位数需在 0 到 6 之间");
            }
            if (style.getValign() != null && !Set.of("top", "middle", "bottom").contains(style.getValign())) {
                style.setValign(null);
            }
            String image = style.getImage();
            if (image != null && !image.isBlank()) {
                String trimmed = image.trim();
                if (trimmed.length() > 500 || !(trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("data:image"))) {
                    style.setImage(null);
                } else {
                    style.setImage(trimmed);
                }
            }
        }
        if (cell.getRules() == null) {
            cell.setRules(new ArrayList<>());
        }
        if (cell.getRules().size() > 4) {
            throw new IllegalArgumentException("条件样式最多 4 条");
        }
        for (CellRule rule : cell.getRules()) {
            if (rule == null || rule.getOp() == null || !Set.of("gt", "gte", "lt", "lte", "eq", "ne", "contains").contains(rule.getOp())) {
                throw new IllegalArgumentException("条件样式比较方式无效");
            }
            if (rule.getValue() != null && rule.getValue().length() > 64) {
                rule.setValue(rule.getValue().substring(0, 64));
            }
        }
    }

    private static void validateDicts(ReportTemplate template) {
        if (template.getDicts() == null) {
            template.setDicts(new ArrayList<>());
        }
        if (template.getDicts().size() > 20) {
            throw new IllegalArgumentException("数据字典最多 20 个");
        }
        Set<String> names = new HashSet<>();
        for (DataDict dict : template.getDicts()) {
            if (dict == null || dict.getName() == null || !dict.getName().matches("[A-Za-z_][A-Za-z0-9_]{0,31}")) {
                throw new IllegalArgumentException("字典名称无效");
            }
            if (!names.add(dict.getName())) {
                throw new IllegalArgumentException("字典名称重复：" + dict.getName());
            }
            if (dict.getItems() == null) {
                dict.setItems(new ArrayList<>());
            }
            if (dict.getItems().size() > 50) {
                throw new IllegalArgumentException("每个字典最多 50 项");
            }
            for (DictItem item : dict.getItems()) {
                if (item == null || item.getValue() == null || item.getValue().isBlank()) {
                    throw new IllegalArgumentException("字典项需要原值");
                }
                if (item.getValue().length() > 64) {
                    item.setValue(item.getValue().substring(0, 64));
                }
                if (item.getLabel() == null || item.getLabel().isBlank()) {
                    item.setLabel(item.getValue());
                } else if (item.getLabel().length() > 64) {
                    item.setLabel(item.getLabel().substring(0, 64));
                }
            }
        }
    }

    private static void validatePivot(ReportTemplate template) {
        ReportPivot pivot = template.getPivot();
        if (pivot == null || isBlank(pivot.getDataset())) {
            template.setPivot(null);
            return;
        }
        requireIdent(pivot.getDataset(), "交叉表数据集无效");
        List<String> rowFields = pivotAxis(pivot.getRowFields(), pivot.getRowField(), "交叉表行字段无效", "交叉表行分组最多两级");
        List<String> colFields = pivotAxis(pivot.getColFields(), pivot.getColField(), "交叉表列字段无效", "交叉表列分组最多两级");
        pivot.setRowFields(rowFields);
        pivot.setColFields(colFields);
        pivot.setRowField(rowFields.get(0));
        pivot.setColField(colFields.get(0));
        pivot.setRowLabels(cleanLabels(pivot.getRowLabels()));
        requireIdent(pivot.getValueField(), "交叉表数值字段无效");
        if (pivot.getRow() < 0 || pivot.getCol() < 0
                || pivot.getRow() >= template.getRowCount() || pivot.getCol() >= template.getColCount()) {
            throw new IllegalArgumentException("交叉表位置超出表格");
        }
    }

    private static List<String> pivotAxis(List<String> many, String single, String invalid, String tooMany) {
        List<String> fields = new ArrayList<>();
        if (many != null) {
            for (String field : many) {
                if (field == null || field.isBlank() || fields.contains(field.trim())) {
                    continue;
                }
                fields.add(field.trim());
            }
        }
        if (fields.isEmpty()) {
            if (isBlank(single)) {
                throw new IllegalArgumentException(invalid);
            }
            fields.add(single.trim());
        }
        if (fields.size() > 2) {
            throw new IllegalArgumentException(tooMany);
        }
        for (String field : fields) {
            requireIdent(field, invalid);
        }
        return fields;
    }

    private static List<String> cleanLabels(List<String> labels) {
        if (labels == null || labels.isEmpty()) {
            return null;
        }
        List<String> cleaned = new ArrayList<>();
        for (String label : labels) {
            if (label == null || label.isBlank()) {
                continue;
            }
            String text = label.trim();
            cleaned.add(text.length() > 32 ? text.substring(0, 32) : text);
            if (cleaned.size() == 2) {
                break;
            }
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static void validateLink(ReportTemplate template) {
        ReportLink link = template.getLink();
        if (link == null || isBlank(link.getMasterDataset())) {
            template.setLink(null);
            return;
        }
        requireIdent(link.getMasterDataset(), "主表数据集无效");
        requireIdent(link.getMasterField(), "主表关联字段无效");
        requireIdent(link.getDetailDataset(), "明细数据集无效");
        requireIdent(link.getDetailField(), "明细关联字段无效");
    }

    private static void requireIdent(String value, String message) {
        if (value == null || !value.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException(message);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    public static int[] parseKey(String key) {
        if (key == null) {
            return null;
        }
        int comma = key.indexOf(',');
        if (comma <= 0 || comma == key.length() - 1) {
            return null;
        }
        try {
            int r = Integer.parseInt(key.substring(0, comma));
            int c = Integer.parseInt(key.substring(comma + 1));
            return new int[]{r, c};
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
