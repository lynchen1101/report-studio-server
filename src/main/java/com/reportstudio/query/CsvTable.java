package com.reportstudio.query;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

public final class CsvTable {
    public static final int MAX_CHARS = 200_000;

    private CsvTable() {
    }

    public static QueryResult parse(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("CSV 内容不能为空");
        }
        if (text.length() > MAX_CHARS) {
            throw new IllegalArgumentException("CSV 不能超过 " + MAX_CHARS + " 个字符");
        }
        List<List<String>> grid = rows(text);
        if (grid.isEmpty() || grid.get(0).stream().allMatch(String::isBlank)) {
            throw new IllegalArgumentException("CSV 需要表头");
        }
        List<String> columns = unique(grid.get(0));
        List<Map<String, Object>> data = new ArrayList<>();
        boolean truncated = false;
        for (int i = 1; i < grid.size(); i++) {
            List<String> values = grid.get(i);
            if (values.size() == 1 && values.get(0).isBlank()) {
                continue;
            }
            if (data.size() >= 2000) {
                truncated = true;
                break;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            for (int c = 0; c < columns.size(); c++) {
                row.put(columns.get(c), c < values.size() ? values.get(c) : "");
            }
            data.add(row);
        }
        return new QueryResult(columns, data, truncated);
    }

    static List<List<String>> rows(String text) {
        List<List<String>> grid = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quote = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quote = false;
                    }
                } else {
                    cell.append(ch);
                }
                continue;
            }
            if (ch == '"') {
                quote = true;
            } else if (ch == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (ch == '\n') {
                row.add(cell.toString());
                cell.setLength(0);
                grid.add(row);
                row = new ArrayList<>();
            } else if (ch != '\r') {
                cell.append(ch);
            }
        }
        if (quote) {
            throw new IllegalArgumentException("CSV 引号没有闭合");
        }
        if (!cell.isEmpty() || !row.isEmpty()) {
            row.add(cell.toString());
            grid.add(row);
        }
        return grid;
    }

    private static List<String> unique(List<String> header) {
        LinkedHashSet<String> used = new LinkedHashSet<>();
        List<String> columns = new ArrayList<>();
        int index = 1;
        for (String raw : header) {
            String name = raw == null || raw.isBlank() ? "col" + index : raw.trim();
            String unique = name;
            int suffix = 2;
            while (!used.add(unique)) {
                unique = name + "_" + suffix++;
            }
            columns.add(unique);
            index++;
        }
        return columns;
    }
}
