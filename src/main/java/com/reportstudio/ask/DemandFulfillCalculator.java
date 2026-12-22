package com.reportstudio.ask;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class DemandFulfillCalculator {
    private static final List<Window> WINDOWS = List.of(
            new Window("2026-10", "2026-09-28", "2026-10-26"),
            new Window("2026-11", "2026-11-02", "2026-11-23"),
            new Window("2026-12", "2026-11-30", "2026-12-28")
    );
    private static final double MIN_DENOM = 5000;

    private DemandFulfillCalculator() {
    }

    static List<Map<String, Object>> compute(List<Map<String, Object>> rows, String organizationCode, String startDate) {
        String monthKey = monthKey(startDate);
        Window window = WINDOWS.stream().filter(item -> item.key.equals(monthKey)).findFirst().orElse(WINDOWS.get(2));
        Map<String, List<Row>> byMaterial = new LinkedHashMap<>();
        Map<String, String> periodStarts = new LinkedHashMap<>();
        for (Map<String, Object> raw : rows) {
            Row row = Row.from(raw);
            if (row.period.isEmpty() || row.material.isEmpty() || row.weekStart.isEmpty()) {
                continue;
            }
            if (organizationCode != null && !organizationCode.isBlank() && !organizationCode.equals(row.org)) {
                continue;
            }
            String start = periodStart(row.period);
            if (start == null || start.compareTo(window.start) < 0 || start.compareTo(window.end) > 0) {
                continue;
            }
            byMaterial.computeIfAbsent(row.org + "|" + row.material, key -> new ArrayList<>()).add(row);
            periodStarts.put(row.period.toLowerCase(), row.period);
        }
        List<String> periods = periodStarts.values().stream()
                .sorted((a, b) -> periodStart(a).compareTo(periodStart(b)))
                .toList();
        List<Map<String, Object>> out = new ArrayList<>();
        if (periods.isEmpty()) {
            return out;
        }
        String first = periods.get(0);
        String last = periods.get(periods.size() - 1);
        List<Double> rates = new ArrayList<>();
        for (List<Row> materialRows : byMaterial.values()) {
            double denom = forecastTotal(materialRows, window, periodStart(first));
            if (denom < MIN_DENOM) {
                continue;
            }
            double numer = receiveForPeriod(materialRows, last);
            rates.add(Math.min(numer / denom, 1) * 100);
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("month", window.key);
        row.put("first_period", first);
        row.put("last_period", last);
        row.put("material_count", rates.size());
        row.put("fulfill_rate", rates.isEmpty() ? null : round(rates.stream().mapToDouble(Double::doubleValue).average().orElse(0)));
        out.add(row);
        return out;
    }

    private static double forecastTotal(List<Row> rows, Window window, String periodStart) {
        double receive = 0;
        double adj = 0;
        for (Row row : rows) {
            if ("RECEIVE".equals(row.source)
                    && row.weekStart.compareTo(window.start) >= 0
                    && row.weekStart.compareTo(periodStart) < 0) {
                receive += row.qty;
            }
            if ("MRP_ADJ".equals(row.source)
                    && row.weekStart.compareTo(periodStart) >= 0
                    && row.weekStart.compareTo(window.end) <= 0) {
                adj += row.qty;
            }
        }
        return receive + adj;
    }

    private static double receiveForPeriod(List<Row> rows, String period) {
        double sum = 0;
        for (Row row : rows) {
            if ("RECEIVE".equals(row.source) && row.period.equalsIgnoreCase(period)) {
                sum += row.qty;
            }
        }
        return sum;
    }

    private static String monthKey(String startDate) {
        if (startDate != null && startDate.length() >= 7) {
            return startDate.substring(0, 7);
        }
        return "2026-12";
    }

    private static String periodStart(String code) {
        if (code == null) {
            return null;
        }
        String digits = code.replaceAll(".*?(\\d{8})$", "$1");
        if (digits.length() != 8) {
            return null;
        }
        return digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-" + digits.substring(6, 8);
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private record Window(String key, String start, String end) {
    }

    private record Row(String period, String org, String material, String weekStart, double qty, String source) {
        static Row from(Map<String, Object> raw) {
            return new Row(
                    str(raw.get("planning_period_code")),
                    str(raw.get("organization_code")),
                    str(raw.get("material")),
                    str(raw.get("week_start")),
                    num(raw.get("org_bucket_qty")),
                    str(raw.get("source_code")).toUpperCase()
            );
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static double num(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value == null ? 0 : Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
