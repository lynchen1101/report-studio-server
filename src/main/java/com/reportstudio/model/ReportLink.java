package com.reportstudio.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ReportLink {
    private String masterDataset;
    private String masterField;
    private String detailDataset;
    private String detailField;

    public String getMasterDataset() {
        return masterDataset;
    }

    public void setMasterDataset(String masterDataset) {
        this.masterDataset = masterDataset;
    }

    public String getMasterField() {
        return masterField;
    }

    public void setMasterField(String masterField) {
        this.masterField = masterField;
    }

    public String getDetailDataset() {
        return detailDataset;
    }

    public void setDetailDataset(String detailDataset) {
        this.detailDataset = detailDataset;
    }

    public String getDetailField() {
        return detailField;
    }

    public void setDetailField(String detailField) {
        this.detailField = detailField;
    }
}
