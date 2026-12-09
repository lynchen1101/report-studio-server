package com.reportstudio.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class CellData {
    private String text;
    private CellBinding binding;
    private CellStyle style;
    private String kind;
    private String dict;
    private List<CellRule> rules = new ArrayList<>();

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    public CellBinding getBinding() {
        return binding;
    }

    public void setBinding(CellBinding binding) {
        this.binding = binding;
    }

    public CellStyle getStyle() {
        return style;
    }

    public void setStyle(CellStyle style) {
        this.style = style;
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public String getDict() {
        return dict;
    }

    public void setDict(String dict) {
        this.dict = dict;
    }

    public List<CellRule> getRules() {
        return rules;
    }

    public void setRules(List<CellRule> rules) {
        this.rules = rules;
    }
}
