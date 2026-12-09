package com.reportstudio.template;

import com.reportstudio.model.CellBinding;
import com.reportstudio.model.CellData;
import com.reportstudio.model.CellStyle;
import com.reportstudio.model.MergeRegion;
import com.reportstudio.model.ReportTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class HorizontalExpander {
    ReportTemplate expand(ReportTemplate source, Map<String, List<Map<String, Object>>> datasets) {
        Band band = find(source);
        if (band == null) {
            return source;
        }
        int max = 0;
        for (int c = band.c1; c <= band.c2; c++) {
            CellData cell = source.getCells().get(band.row + "," + c);
            CellBinding binding = cell == null ? null : cell.getBinding();
            if (binding != null && "right".equals(binding.getExpand())) {
                max = Math.max(max, rows(datasets, binding.getDataset()).size());
            }
        }
        int copies = Math.max(max, 1);
        int width = band.c2 - band.c1 + 1;
        int insert = (copies - 1) * width;
        int colCount = source.getColCount() + insert;
        if (colCount > TemplateValidator.MAX_COLS) {
            throw new IllegalArgumentException("横向扩展超出列数上限");
        }
        ReportTemplate out = shell(source, source.getRowCount(), colCount);
        out.setRowHeights(new ArrayList<>(source.getRowHeights()));
        out.setColWidths(widths(source, band, copies, width));
        out.setMerges(merges(source, band, copies, width, insert));
        out.setCells(cells(source, datasets, band, copies, width, insert));
        return out;
    }

    private Map<String, CellData> cells(ReportTemplate source,
                                        Map<String, List<Map<String, Object>>> datasets,
                                        Band band,
                                        int copies,
                                        int width,
                                        int insert) {
        Map<String, CellData> cells = new LinkedHashMap<>();
        for (Map.Entry<String, CellData> entry : source.getCells().entrySet()) {
            int[] rc = TemplateValidator.parseKey(entry.getKey());
            if (rc == null) {
                continue;
            }
            CellData cell = entry.getValue();
            if (rc[0] == band.row && rc[1] >= band.c1 && rc[1] <= band.c2) {
                for (int copy = 0; copy < copies; copy++) {
                    int column = band.c1 + copy * width + (rc[1] - band.c1);
                    cells.put(rc[0] + "," + column, resolve(cell, datasets, copy));
                }
            } else {
                int column = rc[1] > band.c2 ? rc[1] + insert : rc[1];
                cells.put(rc[0] + "," + column, copy(cell));
            }
        }
        return cells;
    }

    private CellData resolve(CellData source, Map<String, List<Map<String, Object>>> datasets, int index) {
        CellBinding binding = source.getBinding();
        if (binding == null || !"right".equals(binding.getExpand())) {
            return copy(source);
        }
        CellData cell = copy(source);
        cell.setBinding(null);
        List<Map<String, Object>> rows = rows(datasets, binding.getDataset());
        cell.setText(index >= 0 && index < rows.size() ? TemplateExpander.format(rows.get(index).get(binding.getField())) : "");
        return cell;
    }

    private List<MergeRegion> merges(ReportTemplate source, Band band, int copies, int width, int insert) {
        List<MergeRegion> merges = new ArrayList<>();
        for (MergeRegion merge : source.getMerges()) {
            if (merge.getRowSpan() == 1 && merge.getColSpan() == 1) {
                continue;
            }
            int end = merge.getC() + merge.getColSpan() - 1;
            if (end < band.c1) {
                merges.add(merge.copy());
            } else if (merge.getC() > band.c2) {
                MergeRegion copy = merge.copy();
                copy.setC(merge.getC() + insert);
                merges.add(copy);
            } else if (merge.getC() >= band.c1 && end <= band.c2) {
                for (int copyIndex = 0; copyIndex < copies; copyIndex++) {
                    MergeRegion copy = merge.copy();
                    copy.setC(band.c1 + copyIndex * width + (merge.getC() - band.c1));
                    merges.add(copy);
                }
            } else {
                throw new IllegalArgumentException("横向扩展区域与合并交叉");
            }
        }
        return merges;
    }

    private List<Integer> widths(ReportTemplate source, Band band, int copies, int width) {
        List<Integer> widths = new ArrayList<>();
        for (int c = 0; c < source.getColCount(); c++) {
            if (c == band.c1) {
                for (int copy = 0; copy < copies; copy++) {
                    for (int offset = 0; offset < width; offset++) {
                        widths.add(source.getColWidths().get(band.c1 + offset));
                    }
                }
            } else if (c < band.c1 || c > band.c2) {
                widths.add(source.getColWidths().get(c));
            }
        }
        return widths;
    }

    private Band find(ReportTemplate source) {
        Integer row = null;
        int c1 = Integer.MAX_VALUE;
        int c2 = -1;
        for (Map.Entry<String, CellData> entry : source.getCells().entrySet()) {
            int[] rc = TemplateValidator.parseKey(entry.getKey());
            CellBinding binding = entry.getValue() == null ? null : entry.getValue().getBinding();
            if (rc == null || binding == null || covered(source, rc[0], rc[1])) {
                continue;
            }
            if ("down".equals(binding.getExpand()) && row != null && row == rc[0]) {
                throw new IllegalArgumentException("同一行不能同时向下和向右扩展");
            }
            if (!"right".equals(binding.getExpand())) {
                continue;
            }
            if (row == null) {
                row = rc[0];
            } else if (row != rc[0]) {
                throw new IllegalArgumentException("只允许一个横向扩展行");
            }
            c1 = Math.min(c1, rc[1]);
            c2 = Math.max(c2, rc[1]);
        }
        if (row == null) {
            return null;
        }
        for (int c = c1; c <= c2; c++) {
            CellData cell = source.getCells().get(row + "," + c);
            if (cell != null && cell.getBinding() != null && "down".equals(cell.getBinding().getExpand())) {
                throw new IllegalArgumentException("同一行不能同时向下和向右扩展");
            }
        }
        return new Band(row, c1, c2);
    }

    private static ReportTemplate shell(ReportTemplate source, int rows, int cols) {
        ReportTemplate out = new ReportTemplate();
        out.setRowCount(rows);
        out.setColCount(cols);
        out.setParams(source.getParams());
        out.setCharts(source.getCharts());
        out.setGroup(source.getGroup());
        out.setDicts(source.getDicts());
        out.setPivot(source.getPivot());
        out.setLink(source.getLink());
        out.setFreezeRows(source.getFreezeRows());
        out.setFreezeCols(source.getFreezeCols());
        out.setMerges(new ArrayList<>());
        out.setCells(new LinkedHashMap<>());
        return out;
    }

    private static CellData copy(CellData source) {
        CellData cell = new CellData();
        cell.setText(source.getText());
        cell.setBinding(source.getBinding());
        cell.setKind(source.getKind());
        cell.setDict(source.getDict());
        cell.setRules(source.getRules());
        if (source.getStyle() != null) {
            cell.setStyle(source.getStyle().copy());
        }
        return cell;
    }

    private static List<Map<String, Object>> rows(Map<String, List<Map<String, Object>>> datasets, String name) {
        List<Map<String, Object>> rows = datasets == null ? null : datasets.get(name);
        return rows == null ? List.of() : rows;
    }

    private static boolean covered(ReportTemplate template, int r, int c) {
        for (MergeRegion merge : template.getMerges()) {
            boolean inside = r >= merge.getR() && r < merge.getR() + merge.getRowSpan()
                    && c >= merge.getC() && c < merge.getC() + merge.getColSpan();
            if (inside && (r != merge.getR() || c != merge.getC())) {
                return true;
            }
        }
        return false;
    }

    private record Band(int row, int c1, int c2) {
    }
}
