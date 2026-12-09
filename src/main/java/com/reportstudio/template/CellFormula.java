package com.reportstudio.template;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CellFormula {
    private static final Pattern ROW = Pattern.compile("(?i)^=\\s*ROW\\s*\\(\\s*\\)\\s*$");
    private static final Pattern CALL = Pattern.compile(
            "(?i)^=\\s*(SUM|COUNT|AVG|MAX|MIN)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\.\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)\\s*$");
    private static final Pattern SCALAR = Pattern.compile(
            "(?i)^=\\s*(UPPER|LOWER|TRIM|LEN|YEAR|MONTH|DAY)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\.\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)\\s*$");
    private static final Pattern SLICED = Pattern.compile(
            "(?i)^=\\s*(LEFT|RIGHT|ROUND)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\.\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*,\\s*(\\d{1,3})\\s*\\)\\s*$");
    private static final Pattern IF = Pattern.compile(
            "(?i)^=\\s*IF\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\.\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*(>=|<=|!=|>|<|=)\\s*([^,]+?)\\s*,\\s*([^,]+?)\\s*,\\s*([^)]+?)\\s*\\)\\s*$");
    private static final Pattern FIELD = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s*\\.\\s*[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern DATE = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})");

    private CellFormula() {
    }

    public static boolean isFormula(String text) {
        return text != null && text.trim().startsWith("=");
    }

    public static Set<String> datasets(String text) {
        Set<String> names = new LinkedHashSet<>();
        if (!isFormula(text)) {
            return names;
        }
        Matcher matcher = FIELD.matcher(text);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    public static Set<String> datasetsIn(Iterable<String> texts) {
        Set<String> names = new LinkedHashSet<>();
        if (texts == null) {
            return names;
        }
        for (String text : texts) {
            names.addAll(datasets(text));
        }
        return names;
    }

    public static String eval(String text,
                              Map<String, List<Map<String, Object>>> datasets,
                              List<Integer> scope,
                              int rowNumber) {
        return eval(text, datasets, scope, rowNumber, null);
    }

    public static String eval(String text,
                              Map<String, List<Map<String, Object>>> datasets,
                              List<Integer> scope,
                              int rowNumber,
                              Integer valueIndex) {
        String trimmed = text == null ? "" : text.trim();
        if (ROW.matcher(trimmed).matches()) {
            return rowNumber > 0 ? Integer.toString(rowNumber) : "";
        }
        Matcher matcher = CALL.matcher(trimmed);
        if (matcher.matches()) {
            return aggregate(matcher.group(1), rows(datasets, matcher.group(2)), scope, matcher.group(3));
        }
        matcher = SCALAR.matcher(trimmed);
        if (matcher.matches()) {
            return scalar(matcher.group(1), textAt(rows(datasets, matcher.group(2)), scope, valueIndex, matcher.group(3)));
        }
        matcher = SLICED.matcher(trimmed);
        if (matcher.matches()) {
            return sliced(matcher.group(1), textAt(rows(datasets, matcher.group(2)), scope, valueIndex, matcher.group(3)),
                    Integer.parseInt(matcher.group(4)));
        }
        matcher = IF.matcher(trimmed);
        if (matcher.matches()) {
            String left = textAt(rows(datasets, matcher.group(1)), scope, valueIndex, matcher.group(2));
            return compare(left, matcher.group(3), matcher.group(4).trim()) ? matcher.group(5).trim() : matcher.group(6).trim();
        }
        throw new IllegalArgumentException("无法识别的公式：" + trimmed);
    }

    public static String sum(List<Map<String, Object>> rows, List<Integer> indexes, String field) {
        List<BigDecimal> numbers = numbers(rows, indexes, field);
        if (numbers == null) {
            return "";
        }
        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal number : numbers) {
            total = total.add(number);
        }
        return numbers.isEmpty() ? "" : TemplateExpander.format(total);
    }

    static BigDecimal decimal(Object value) {
        if (value == null || value instanceof Boolean) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        String text = String.valueOf(value).trim().replace(",", "");
        if (text.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String aggregate(String function, List<Map<String, Object>> rows, List<Integer> scope, String field) {
        List<Integer> indexes = scope == null ? all(rows.size()) : scope;
        if ("COUNT".equalsIgnoreCase(function)) {
            int count = 0;
            for (int index : indexes) {
                if (index < 0 || index >= rows.size()) {
                    continue;
                }
                Object value = rows.get(index).get(field);
                if (value != null && !String.valueOf(value).isBlank()) {
                    count++;
                }
            }
            return Integer.toString(count);
        }
        List<BigDecimal> numbers = numbers(rows, indexes, field);
        if (numbers == null || numbers.isEmpty()) {
            return "";
        }
        return switch (function.toUpperCase(Locale.ROOT)) {
            case "AVG" -> TemplateExpander.format(numbers.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                    .divide(BigDecimal.valueOf(numbers.size()), 6, RoundingMode.HALF_UP));
            case "MAX" -> TemplateExpander.format(numbers.stream().max(BigDecimal::compareTo).orElseThrow());
            case "MIN" -> TemplateExpander.format(numbers.stream().min(BigDecimal::compareTo).orElseThrow());
            default -> sum(rows, indexes, field);
        };
    }

    private static List<BigDecimal> numbers(List<Map<String, Object>> rows, List<Integer> indexes, String field) {
        List<BigDecimal> numbers = new ArrayList<>();
        if (rows == null || indexes == null) {
            return numbers;
        }
        for (int index : indexes) {
            if (index < 0 || index >= rows.size()) {
                continue;
            }
            Object value = rows.get(index).get(field);
            if (value == null || String.valueOf(value).isBlank()) {
                continue;
            }
            BigDecimal number = decimal(value);
            if (number == null) {
                return null;
            }
            numbers.add(number);
        }
        return numbers;
    }

    private static String scalar(String function, String text) {
        return switch (function.toUpperCase(Locale.ROOT)) {
            case "UPPER" -> text.toUpperCase(Locale.ROOT);
            case "LOWER" -> text.toLowerCase(Locale.ROOT);
            case "TRIM" -> text.trim();
            case "LEN" -> Integer.toString(text.length());
            case "YEAR" -> datePart(text, 1);
            case "MONTH" -> datePart(text, 2);
            case "DAY" -> datePart(text, 3);
            default -> "";
        };
    }

    private static String sliced(String function, String text, int count) {
        int size = Math.max(0, count);
        return switch (function.toUpperCase(Locale.ROOT)) {
            case "LEFT" -> text.substring(0, Math.min(size, text.length()));
            case "RIGHT" -> text.substring(Math.max(0, text.length() - size));
            default -> {
                BigDecimal number = decimal(text);
                yield number == null ? "" : number.setScale(Math.min(size, 6), RoundingMode.HALF_UP).toPlainString();
            }
        };
    }

    private static String datePart(String text, int group) {
        Matcher matcher = DATE.matcher(text.trim());
        if (!matcher.find()) {
            return "";
        }
        String part = matcher.group(group);
        return group == 1 ? part : Integer.toString(Integer.parseInt(part));
    }

    private static boolean compare(String left, String op, String right) {
        BigDecimal leftNumber = decimal(left);
        BigDecimal rightNumber = decimal(right);
        if (leftNumber != null && rightNumber != null) {
            int compared = leftNumber.compareTo(rightNumber);
            return switch (op) {
                case ">" -> compared > 0;
                case ">=" -> compared >= 0;
                case "<" -> compared < 0;
                case "<=" -> compared <= 0;
                case "!=" -> compared != 0;
                default -> compared == 0;
            };
        }
        int compared = left.compareTo(right);
        return switch (op) {
            case ">" -> compared > 0;
            case ">=" -> compared >= 0;
            case "<" -> compared < 0;
            case "<=" -> compared <= 0;
            case "!=" -> compared != 0;
            default -> compared == 0;
        };
    }

    private static String textAt(List<Map<String, Object>> rows, List<Integer> scope, Integer valueIndex, String field) {
        int index = valueIndex != null ? valueIndex : (scope != null && !scope.isEmpty() ? scope.get(0) : 0);
        if (index < 0 || index >= rows.size()) {
            return "";
        }
        return TemplateExpander.format(rows.get(index).get(field));
    }

    private static List<Map<String, Object>> rows(Map<String, List<Map<String, Object>>> datasets, String name) {
        if (datasets == null) {
            return List.of();
        }
        return datasets.getOrDefault(name, List.of());
    }

    private static List<Integer> all(int size) {
        List<Integer> indexes = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            indexes.add(i);
        }
        return indexes;
    }
}
