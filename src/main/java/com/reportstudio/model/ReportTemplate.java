package com.reportstudio.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ReportTemplate {
    private int rowCount;
    private int colCount;
    private List<Integer> colWidths = new ArrayList<>();
    private List<Integer> rowHeights = new ArrayList<>();
    private List<MergeRegion> merges = new ArrayList<>();
    private Map<String, CellData> cells = new LinkedHashMap<>();
    private List<ReportParam> params = new ArrayList<>();
    private List<ReportChart> charts = new ArrayList<>();
    private ReportGroup group;
    private int freezeRows;
    private int freezeCols;
    private List<DataDict> dicts = new ArrayList<>();
    private ReportPivot pivot;
    private ReportLink link;

    public static ReportTemplate createDefault() {
        ReportTemplate template = new ReportTemplate();
        template.rowCount = 20;
        template.colCount = 8;
        template.colWidths = new ArrayList<>();
        template.rowHeights = new ArrayList<>();
        for (int i = 0; i < template.colCount; i++) {
            template.colWidths.add(120);
        }
        for (int i = 0; i < template.rowCount; i++) {
            template.rowHeights.add(28);
        }
        CellData title = new CellData();
        title.setText("报表标题");
        CellStyle style = new CellStyle();
        style.setBold(true);
        style.setFontSize(18);
        style.setAlign("center");
        title.setStyle(style);
        template.cells.put("0,0", title);
        template.merges.add(new MergeRegion(0, 0, 1, template.colCount));
        return template;
    }

    public int getRowCount() {
        return rowCount;
    }

    public void setRowCount(int rowCount) {
        this.rowCount = rowCount;
    }

    public int getColCount() {
        return colCount;
    }

    public void setColCount(int colCount) {
        this.colCount = colCount;
    }

    public List<Integer> getColWidths() {
        return colWidths;
    }

    public void setColWidths(List<Integer> colWidths) {
        this.colWidths = colWidths;
    }

    public List<Integer> getRowHeights() {
        return rowHeights;
    }

    public void setRowHeights(List<Integer> rowHeights) {
        this.rowHeights = rowHeights;
    }

    public List<MergeRegion> getMerges() {
        return merges;
    }

    public void setMerges(List<MergeRegion> merges) {
        this.merges = merges;
    }

    public Map<String, CellData> getCells() {
        return cells;
    }

    public void setCells(Map<String, CellData> cells) {
        this.cells = cells;
    }

    public List<ReportParam> getParams() {
        return params;
    }

    public void setParams(List<ReportParam> params) {
        this.params = params;
    }

    public List<ReportChart> getCharts() {
        return charts;
    }

    public void setCharts(List<ReportChart> charts) {
        this.charts = charts;
    }

    public ReportGroup getGroup() {
        return group;
    }

    public void setGroup(ReportGroup group) {
        this.group = group;
    }

    public int getFreezeRows() {
        return freezeRows;
    }

    public void setFreezeRows(int freezeRows) {
        this.freezeRows = freezeRows;
    }

    public int getFreezeCols() {
        return freezeCols;
    }

    public void setFreezeCols(int freezeCols) {
        this.freezeCols = freezeCols;
    }

    public List<DataDict> getDicts() {
        return dicts;
    }

    public void setDicts(List<DataDict> dicts) {
        this.dicts = dicts;
    }

    public ReportPivot getPivot() {
        return pivot;
    }

    public void setPivot(ReportPivot pivot) {
        this.pivot = pivot;
    }

    public ReportLink getLink() {
        return link;
    }

    public void setLink(ReportLink link) {
        this.link = link;
    }
}
