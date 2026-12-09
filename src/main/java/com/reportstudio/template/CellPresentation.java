package com.reportstudio.template;

import com.reportstudio.model.CellData;
import com.reportstudio.model.CellRule;
import com.reportstudio.model.CellStyle;
import com.reportstudio.model.DataDict;
import com.reportstudio.model.DictItem;
import com.reportstudio.model.ReportTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;

public final class CellPresentation {
    private CellPresentation() {
    }

    public static void apply(ReportTemplate template, CellData source, CellData target) {
        if (source == null || target == null) {
            return;
        }
        if (source.getKind() != null && !source.getKind().isBlank() && !"text".equals(source.getKind())) {
            target.setKind(source.getKind());
        }
        if (source.getDict() != null && !source.getDict().isBlank() && template != null && template.getDicts() != null) {
            for (DataDict dict : template.getDicts()) {
                if (dict == null || !source.getDict().equals(dict.getName()) || dict.getItems() == null) {
                    continue;
                }
                for (DictItem item : dict.getItems()) {
                    if (item != null && item.getValue() != null && item.getValue().equals(target.getText())) {
                        target.setText(item.getLabel() == null ? item.getValue() : item.getLabel());
                    }
                }
            }
        }
        Integer decimals = source.getStyle() == null ? null : source.getStyle().getDecimals();
        if (decimals != null && target.getText() != null && !target.getText().isBlank()) {
            BigDecimal number = CellFormula.decimal(target.getText());
            if (number != null) {
                target.setText(number.setScale(Math.max(0, Math.min(6, decimals)), RoundingMode.HALF_UP).toPlainString());
            }
        }
        if (source.getRules() == null) {
            return;
        }
        String text = target.getText() == null ? "" : target.getText();
        for (CellRule rule : source.getRules()) {
            if (rule == null || !matches(rule, text)) {
                continue;
            }
            CellStyle style = target.getStyle() == null ? new CellStyle() : target.getStyle();
            if (rule.getColor() != null && !rule.getColor().isBlank()) {
                style.setColor(rule.getColor());
            }
            if (rule.getBackground() != null && !rule.getBackground().isBlank()) {
                style.setBackground(rule.getBackground());
            }
            target.setStyle(style);
            return;
        }
    }

    private static boolean matches(CellRule rule, String text) {
        String op = rule.getOp() == null ? "" : rule.getOp();
        String expected = rule.getValue() == null ? "" : rule.getValue();
        if ("contains".equals(op)) {
            return text.contains(expected);
        }
        if ("eq".equals(op)) {
            return text.equals(expected);
        }
        if ("ne".equals(op)) {
            return !text.equals(expected);
        }
        BigDecimal left = CellFormula.decimal(text);
        BigDecimal right = CellFormula.decimal(expected);
        if (left == null || right == null) {
            return false;
        }
        int compared = left.compareTo(right);
        return switch (op) {
            case "gt" -> compared > 0;
            case "gte" -> compared >= 0;
            case "lt" -> compared < 0;
            case "lte" -> compared <= 0;
            default -> false;
        };
    }
}
