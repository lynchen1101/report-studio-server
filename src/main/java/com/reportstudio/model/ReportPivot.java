package com.reportstudio.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ReportPivot {
    private String dataset;
    private String rowField;
    private String colField;
    private String valueField;
    private List<String> rowFields;
    private List<String> colFields;
    private List<String> rowLabels;
    private int row;
    private int col;

    public String getDataset() {
        return dataset;
    }

    public void setDataset(String dataset) {
        this.dataset = dataset;
    }

    public String getRowField() {
        return rowField;
    }

    public void setRowField(String rowField) {
        this.rowField = rowField;
    }

    public String getColField() {
        return colField;
    }

    public void setColField(String colField) {
        this.colField = colField;
    }

    public String getValueField() {
        return valueField;
    }

    public void setValueField(String valueField) {
        this.valueField = valueField;
    }

    public List<String> getRowFields() {
        return rowFields;
    }

    public void setRowFields(List<String> rowFields) {
        this.rowFields = rowFields;
    }

    public List<String> getColFields() {
        return colFields;
    }

    public void setColFields(List<String> colFields) {
        this.colFields = colFields;
    }

    public List<String> getRowLabels() {
        return rowLabels;
    }

    public void setRowLabels(List<String> rowLabels) {
        this.rowLabels = rowLabels;
    }

    public int getRow() {
        return row;
    }

    public void setRow(int row) {
        this.row = row;
    }

    public int getCol() {
        return col;
    }

    public void setCol(int col) {
        this.col = col;
    }
}
