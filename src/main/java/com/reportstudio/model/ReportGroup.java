package com.reportstudio.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ReportGroup {
    private String field;
    private List<String> fields = new ArrayList<>();
    private Boolean subtotal;
    private Boolean total;
    private String subtotalLabel;
    private String totalLabel;

    public String getField() {
        return field;
    }

    public void setField(String field) {
        this.field = field;
    }

    public List<String> getFields() {
        return fields;
    }

    public void setFields(List<String> fields) {
        this.fields = fields;
    }

    public Boolean getSubtotal() {
        return subtotal;
    }

    public void setSubtotal(Boolean subtotal) {
        this.subtotal = subtotal;
    }

    public Boolean getTotal() {
        return total;
    }

    public void setTotal(Boolean total) {
        this.total = total;
    }

    public String getSubtotalLabel() {
        return subtotalLabel;
    }

    public void setSubtotalLabel(String subtotalLabel) {
        this.subtotalLabel = subtotalLabel;
    }

    public String getTotalLabel() {
        return totalLabel;
    }

    public void setTotalLabel(String totalLabel) {
        this.totalLabel = totalLabel;
    }

    public boolean showSubtotal() {
        return subtotal == null || subtotal;
    }

    public boolean showTotal() {
        return total == null || total;
    }
}
