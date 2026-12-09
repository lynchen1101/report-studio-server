package com.reportstudio.template;

import com.reportstudio.model.CellBinding;
import com.reportstudio.model.CellData;
import com.reportstudio.model.MergeRegion;
import com.reportstudio.model.ReportLink;
import com.reportstudio.model.ReportTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class MasterDetailExpander {
    ReportTemplate expand(ReportTemplate source, Map<String, List<Map<String, Object>>> datasets) {
        ReportLink link = source.getLink();
        int masterRow = rowOf(source, link.getMasterDataset());
        int detailRow = rowOf(source, link.getDetailDataset());
        if (masterRow < 0 || detailRow < 0) {
            throw new IllegalArgumentException("主从表需要各自的向下扩展行");
        }
        if (detailRow != masterRow + 1) {
            throw new IllegalArgumentException("明细行需要紧挨在主表行下面");
        }
        List<Map<String, Object>> masters = rows(datasets, link.getMasterDataset());
        List<Map<String, Object>> details = rows(datasets, link.getDetailDataset());
        List<Line> lines = lines(masters, details, link);
        int insert = lines.size() - 2;
        int rowCount = source.getRowCount() + insert;
        if (rowCount > TemplateValidator.MAX_ROWS) {
            throw new IllegalArgumentException("主从扩展超出行数上限");
        }
        ReportTemplate out = new ReportTemplate();
        out.setRowCount(rowCount);
        out.setColCount(source.getColCount());
        out.setColWidths(new ArrayList<>(source.getColWidths()));
        out.setRowHeights(heights(source, masterRow, detailRow, lines));
        out.setMerges(merges(source, masterRow, detailRow, lines, insert));
        out.setCells(cells(source, datasets, masterRow, detailRow, lines, insert));
        out.setFreezeRows(source.getFreezeRows());
        out.setFreezeCols(source.getFreezeCols());
        return out;
    }

    private Map<String, CellData> cells(ReportTemplate source,
                                        Map<String, List<Map<String, Object>>> datasets,
                                        int masterRow,
                                        int detailRow,
                                        List<Line> lines,
                                        int insert) {
        Map<String, CellData> cells = new LinkedHashMap<>();
        for (Map.Entry<String, CellData> entry : source.getCells().entrySet()) {
            int[] rc = TemplateValidator.parseKey(entry.getKey());
            if (rc == null || covered(source, rc[0], rc[1])) {
                continue;
            }
            if (rc[0] == masterRow || rc[0] == detailRow) {
                continue;
            }
            int row = rc[0] > detailRow ? rc[0] + insert : rc[0];
            cells.put(row + "," + rc[1], render(source, entry.getValue(), datasets, 0, row + 1));
        }
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            int sourceRow = line.master ? masterRow : detailRow;
            int outputRow = masterRow + i;
            for (int c = 0; c < source.getColCount(); c++) {
                CellData cell = source.getCells().get(sourceRow + "," + c);
                if (cell == null || covered(source, sourceRow, c)) {
                    continue;
                }
                cells.put(outputRow + "," + c, render(source, cell, datasets, line.index, outputRow + 1));
            }
        }
        return cells;
    }

    private CellData render(ReportTemplate template,
                            CellData source,
                            Map<String, List<Map<String, Object>>> datasets,
                            int index,
                            int rowNumber) {
        CellData cell = new CellData();
        if (source.getStyle() != null) {
            cell.setStyle(source.getStyle().copy());
        }
        CellBinding binding = source.getBinding();
        if (binding != null) {
            if (index < 0) {
                cell.setText("");
            } else {
                List<Map<String, Object>> rows = rows(datasets, binding.getDataset());
                cell.setText(index < rows.size() ? TemplateExpander.format(rows.get(index).get(binding.getField())) : "");
            }
        } else {
            String text = source.getText() == null ? "" : source.getText();
            cell.setText(CellFormula.isFormula(text)
                    ? CellFormula.eval(text, datasets, null, rowNumber, index >= 0 ? index : null)
                    : text);
        }
        CellPresentation.apply(template, source, cell);
        return cell;
    }

    private List<Line> lines(List<Map<String, Object>> masters, List<Map<String, Object>> details, ReportLink link) {
        List<Line> lines = new ArrayList<>();
        if (masters.isEmpty()) {
            lines.add(new Line(true, -1));
            lines.add(new Line(false, -1));
            return lines;
        }
        for (int i = 0; i < masters.size(); i++) {
            lines.add(new Line(true, i));
            String key = TemplateExpander.format(masters.get(i).get(link.getMasterField()));
            boolean any = false;
            for (int j = 0; j < details.size(); j++) {
                if (key.equals(TemplateExpander.format(details.get(j).get(link.getDetailField())))) {
                    lines.add(new Line(false, j));
                    any = true;
                }
            }
            if (!any) {
                lines.add(new Line(false, -1));
            }
        }
        return lines;
    }

    private List<Integer> heights(ReportTemplate source, int masterRow, int detailRow, List<Line> lines) {
        List<Integer> heights = new ArrayList<>();
        for (int r = 0; r < masterRow; r++) {
            heights.add(source.getRowHeights().get(r));
        }
        for (Line line : lines) {
            heights.add(source.getRowHeights().get(line.master ? masterRow : detailRow));
        }
        for (int r = detailRow + 1; r < source.getRowCount(); r++) {
            heights.add(source.getRowHeights().get(r));
        }
        return heights;
    }

    private List<MergeRegion> merges(ReportTemplate source, int masterRow, int detailRow, List<Line> lines, int insert) {
        List<MergeRegion> merges = new ArrayList<>();
        for (MergeRegion merge : source.getMerges()) {
            if (merge.getRowSpan() == 1 && merge.getColSpan() == 1) {
                continue;
            }
            int end = merge.getR() + merge.getRowSpan() - 1;
            if (end < masterRow) {
                merges.add(merge.copy());
            } else if (merge.getR() > detailRow) {
                MergeRegion copy = merge.copy();
                copy.setR(merge.getR() + insert);
                merges.add(copy);
            } else if (merge.getR() == masterRow && merge.getRowSpan() == 1) {
                duplicate(merges, merge, lines, masterRow, true);
            } else if (merge.getR() == detailRow && merge.getRowSpan() == 1) {
                duplicate(merges, merge, lines, masterRow, false);
            } else if (merge.getR() < masterRow && end > detailRow) {
                MergeRegion copy = merge.copy();
                copy.setRowSpan(merge.getRowSpan() + insert);
                merges.add(copy);
            } else {
                throw new IllegalArgumentException("主从区域与合并交叉");
            }
        }
        return merges;
    }

    private void duplicate(List<MergeRegion> merges, MergeRegion merge, List<Line> lines, int masterRow, boolean master) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).master != master) {
                continue;
            }
            MergeRegion copy = merge.copy();
            copy.setR(masterRow + i);
            merges.add(copy);
        }
    }

    private int rowOf(ReportTemplate source, String dataset) {
        Integer row = null;
        for (Map.Entry<String, CellData> entry : source.getCells().entrySet()) {
            int[] rc = TemplateValidator.parseKey(entry.getKey());
            CellBinding binding = entry.getValue() == null ? null : entry.getValue().getBinding();
            if (rc == null || binding == null || !"down".equals(binding.getExpand()) || covered(source, rc[0], rc[1])) {
                continue;
            }
            if (!dataset.equals(binding.getDataset())) {
                continue;
            }
            if (row != null && row != rc[0]) {
                throw new IllegalArgumentException("同一个主从数据集只能占一行");
            }
            row = rc[0];
        }
        return row == null ? -1 : row;
    }

    private static List<Map<String, Object>> rows(Map<String, List<Map<String, Object>>> datasets, String name) {
        List<Map<String, Object>> rows = datasets == null ? null : datasets.get(name);
        return rows == null ? List.of() : rows;
    }

    private static boolean covered(ReportTemplate source, int r, int c) {
        for (MergeRegion merge : source.getMerges()) {
            boolean inside = r >= merge.getR() && r < merge.getR() + merge.getRowSpan()
                    && c >= merge.getC() && c < merge.getC() + merge.getColSpan();
            if (inside && (r != merge.getR() || c != merge.getC())) {
                return true;
            }
        }
        return false;
    }

    private record Line(boolean master, int index) {
    }
}
