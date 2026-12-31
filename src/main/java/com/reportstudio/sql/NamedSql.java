package com.reportstudio.sql;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

public final class NamedSql {
    public record Prepared(String sql, List<String> names) {
    }

    private NamedSql() {
    }

    public static Prepared prepare(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        List<String> names = new ArrayList<>();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (inSingle) {
                out.append(ch);
                if (ch == '\\' && i + 1 < sql.length()) {
                    out.append(sql.charAt(++i));
                } else if (ch == '\'') {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                        out.append(sql.charAt(++i));
                    } else {
                        inSingle = false;
                    }
                }
                continue;
            }
            if (inDouble) {
                out.append(ch);
                if (ch == '\\' && i + 1 < sql.length()) {
                    out.append(sql.charAt(++i));
                } else if (ch == '"') {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == '"') {
                        out.append(sql.charAt(++i));
                    } else {
                        inDouble = false;
                    }
                }
                continue;
            }
            if (ch == '\'') {
                inSingle = true;
                out.append(ch);
                continue;
            }
            if (ch == '"') {
                inDouble = true;
                out.append(ch);
                continue;
            }
            if (ch == ':' && i + 1 < sql.length()) {
                char next = sql.charAt(i + 1);
                if (next == ':') {
                    out.append("::");
                    i++;
                    continue;
                }
                if (isNameStart(next)) {
                    int end = i + 2;
                    while (end < sql.length() && isNamePart(sql.charAt(end))) {
                        end++;
                    }
                    names.add(sql.substring(i + 1, end));
                    out.append('?');
                    i = end - 1;
                    continue;
                }
            }
            out.append(ch);
        }
        return new Prepared(out.toString(), List.copyOf(names));
    }

    public static List<String> uniqueNames(String sql) {
        if (sql == null || sql.isBlank()) {
            return List.of();
        }
        return List.copyOf(new LinkedHashSet<>(prepare(sql).names()));
    }

    private static boolean isNameStart(char ch) {
        return ch == '_' || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    private static boolean isNamePart(char ch) {
        return isNameStart(ch) || (ch >= '0' && ch <= '9');
    }
}
