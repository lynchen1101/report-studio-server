package com.reportstudio.model;

import java.util.List;

public record ReportSqlParam(
        String name,
        String label,
        String type,
        String defaultValue,
        String options,
        List<String> datasets
) {
}
