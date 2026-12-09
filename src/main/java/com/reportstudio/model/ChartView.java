package com.reportstudio.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public record ChartView(String title, String type, String dataset, List<String> categories, List<Double> values) {
    public static ChartView from(ReportChart chart, List<Map<String, Object>> rows) {
        int limit = "pie".equals(chart.getType()) ? 30 : 50;
        List<String> categories = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                if (categories.size() >= limit) {
                    break;
                }
                Object category = row.get(chart.getCategoryField());
                categories.add(category == null ? "" : String.valueOf(category));
                values.add(number(row.get(chart.getValueField())));
            }
        }
        String title = chart.getTitle() == null || chart.getTitle().isBlank() ? chart.getDataset() : chart.getTitle();
        return new ChartView(title, chart.getType(), chart.getDataset(), List.copyOf(categories), List.copyOf(values));
    }

    static double number(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return Double.parseDouble(String.valueOf(value).replace(",", "").trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
