package com.reportstudio.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class MergeRegion {
    private int r;
    private int c;
    private int rowSpan;
    private int colSpan;

    public MergeRegion() {
    }

    public MergeRegion(int r, int c, int rowSpan, int colSpan) {
        this.r = r;
        this.c = c;
        this.rowSpan = rowSpan;
        this.colSpan = colSpan;
    }

    public int getR() {
        return r;
    }

    public void setR(int r) {
        this.r = r;
    }

    public int getC() {
        return c;
    }

    public void setC(int c) {
        this.c = c;
    }

    public int getRowSpan() {
        return rowSpan;
    }

    public void setRowSpan(int rowSpan) {
        this.rowSpan = rowSpan;
    }

    public int getColSpan() {
        return colSpan;
    }

    public void setColSpan(int colSpan) {
        this.colSpan = colSpan;
    }

    public MergeRegion copy() {
        return new MergeRegion(r, c, rowSpan, colSpan);
    }
}
