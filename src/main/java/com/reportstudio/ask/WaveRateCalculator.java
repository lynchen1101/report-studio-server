package com.reportstudio.ask;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class WaveRateCalculator {
    private static final List<Window> WINDOWS = List.of(
            new Window("2026-10", "2026-09-28", "2026-10-26"),
            new Window("2026-11", "2026-11-02", "2026-11-23"),
            new Window("2026-12", "2026-11-30", "2026-12-28")
    );
    private static final double MIN_QTY = 500;

    private WaveRateCalculator() {
    }

    static List<Map<String, Object>> compute(List<Map<String, Object>> rows, String organizationCode) {
        Map<String, List<Row>> byMaterial = new LinkedHashMap<>();
        Map<String, Meta> meta = new LinkedHashMap<>();
        for (Map<String, Object> raw : rows) {
            Row row = Row.from(raw);
            if (row.period.isEmpty() || row.material.isEmpty() || row.weekStart.isEmpty()) {
                continue;
            }
            if (organizationCode != null && !organizationCode.isBlank() && !organizationCode.equals(row.org)) {
                continue;
            }
            byMaterial.computeIfAbsent(row.material, key -> new ArrayList<>()).add(row);
            meta.putIfAbsent(row.material, new Meta(row.lv1, row.lv2, row.lv3, excluded(row)));
        }
        Map<String, List<Period>> periodsByWindow = new TreeMap<>();
        for (List<Row> materialRows : byMaterial.values()) {
            for (Row row : materialRows) {
                String start = periodStart(row.period);
                Window window = windowOf(start);
                if (window == null) {
                    continue;
                }
                periodsByWindow.computeIfAbsent(window.key, key -> new ArrayList<>());
                List<Period> list = periodsByWindow.get(window.key);
                if (list.stream().noneMatch(item -> item.code.equals(row.period))) {
                    list.add(new Period(row.period, start));
                }
            }
        }
        periodsByWindow.values().forEach(list -> list.sort((a, b) -> a.start.compareTo(b.start)));

        Map<String, Map<String, Double>> volByMaterial = new LinkedHashMap<>();
        for (Map.Entry<String, List<Row>> entry : byMaterial.entrySet()) {
            Meta info = meta.get(entry.getKey());
            if (info.excluded) {
                continue;
            }
            Map<String, Double> totals = new LinkedHashMap<>();
            Map<String, Double> vols = new LinkedHashMap<>();
            for (Map.Entry<String, List<Period>> windowEntry : periodsByWindow.entrySet()) {
                Window window = WINDOWS.stream().filter(item -> item.key.equals(windowEntry.getKey())).findFirst().orElse(null);
                if (window == null) {
                    continue;
                }
                List<Period> periods = windowEntry.getValue();
                for (int i = 0; i < periods.size(); i++) {
                    Period current = periods.get(i);
                    double curTotal = periodTotal(entry.getValue(), window, current.start);
                    totals.put(current.code, curTotal);
                    if (i == 0) {
                        continue;
                    }
                    double prevTotal = totals.getOrDefault(periods.get(i - 1).code, 0d);
                    if (prevTotal <= 0 || curTotal < MIN_QTY || prevTotal < MIN_QTY) {
                        continue;
                    }
                    vols.put(current.code, Math.abs(curTotal - prevTotal) / prevTotal * 100);
                }
            }
            volByMaterial.put(entry.getKey(), vols);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        List<Double> periodRates = new ArrayList<>();
        List<String> periodCodes = periodsByWindow.values().stream()
                .flatMap(List::stream)
                .map(item -> item.code)
                .distinct()
                .sorted()
                .toList();
        for (String period : periodCodes) {
            Double rate = hierarchical(period, meta, volByMaterial);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("period", period);
            row.put("wave_rate", rate == null ? null : round(rate));
            out.add(row);
            if (rate != null) {
                periodRates.add(rate);
            }
        }
        if (!periodRates.isEmpty()) {
            Map<String, Object> kpi = new LinkedHashMap<>();
            kpi.put("period", "整体");
            kpi.put("wave_rate", round(periodRates.stream().mapToDouble(Double::doubleValue).average().orElse(0)));
            out.add(0, kpi);
        }
        return out;
    }

    private static Double hierarchical(String period, Map<String, Meta> meta, Map<String, Map<String, Double>> vols) {
        Map<String, List<Double>> lv3 = new LinkedHashMap<>();
        for (Map.Entry<String, Meta> entry : meta.entrySet()) {
            if (entry.getValue().excluded) {
                continue;
            }
            Double vol = vols.getOrDefault(entry.getKey(), Map.of()).get(period);
            if (vol == null) {
                continue;
            }
            String key = entry.getValue().lv1 + "\0" + entry.getValue().lv2 + "\0" + entry.getValue().lv3;
            lv3.computeIfAbsent(key, item -> new ArrayList<>()).add(vol);
        }
        Map<String, List<Double>> lv2 = new LinkedHashMap<>();
        for (Map.Entry<String, List<Double>> entry : lv3.entrySet()) {
            String[] parts = entry.getKey().split("\0", -1);
            lv2.computeIfAbsent(parts[0] + "\0" + parts[1], item -> new ArrayList<>()).add(mean(entry.getValue()));
        }
        List<Double> lv1 = new ArrayList<>();
        Map<String, List<Double>> lv1Groups = new LinkedHashMap<>();
        for (Map.Entry<String, List<Double>> entry : lv2.entrySet()) {
            String lv1Name = entry.getKey().split("\0", -1)[0];
            lv1Groups.computeIfAbsent(lv1Name, item -> new ArrayList<>()).add(mean(entry.getValue()));
        }
        lv1Groups.values().forEach(values -> lv1.add(mean(values)));
        return lv1.isEmpty() ? null : mean(lv1);
    }

    private static double periodTotal(List<Row> buckets, Window window, String periodStart) {
        double receive = 0;
        double adj = 0;
        for (Row bucket : buckets) {
            if ("RECEIVE".equalsIgnoreCase(bucket.source)
                    && bucket.weekStart.compareTo(window.start) >= 0
                    && bucket.weekStart.compareTo(periodStart) <= 0) {
                receive += bucket.qty;
            }
            if ("MRP_ADJ".equalsIgnoreCase(bucket.source)
                    && bucket.weekStart.compareTo(periodStart) >= 0
                    && bucket.weekStart.compareTo(window.end) <= 0) {
                adj += bucket.qty;
            }
        }
        return receive + adj;
    }

    private static boolean excluded(Row row) {
        if (!row.material.startsWith("YC") && row.planner.toUpperCase().contains("YC")) {
            return true;
        }
        return row.material.startsWith("MC") && "委外".equals(row.lv1) && row.planner.isBlank();
    }

    private static Window windowOf(String periodStart) {
        if (periodStart == null) {
            return null;
        }
        return WINDOWS.stream()
                .filter(window -> periodStart.compareTo(window.start) >= 0 && periodStart.compareTo(window.end) <= 0)
                .findFirst()
                .orElse(null);
    }

    private static String periodStart(String code) {
        String digits = code.replaceAll(".*?(\\d{8})$", "$1");
        if (digits.length() != 8) {
            return null;
        }
        return digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-" + digits.substring(6, 8);
    }

    private static double mean(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private record Window(String key, String start, String end) {
    }

    private record Period(String code, String start) {
    }

    private record Meta(String lv1, String lv2, String lv3, boolean excluded) {
    }

    private record Row(String period, String org, String material, String lv1, String lv2, String lv3,
                       String weekStart, double qty, String source, String planner) {
        static Row from(Map<String, Object> raw) {
            return new Row(
                    str(raw.get("planning_period_code")),
                    str(raw.get("organization_code")),
                    str(raw.get("material")),
                    blank(str(raw.get("material_category_lv1")), "未分类"),
                    blank(str(raw.get("material_category_lv2")), "未分类"),
                    blank(str(raw.get("material_category_lv3")), "未分类"),
                    str(raw.get("week_start")),
                    num(raw.get("bucket_qty")),
                    str(raw.get("source_code")),
                    str(raw.get("planner_code"))
            );
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String blank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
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
