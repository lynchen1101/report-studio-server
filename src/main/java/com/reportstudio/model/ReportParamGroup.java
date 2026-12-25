package com.reportstudio.model;

import java.util.List;

public record ReportParamGroup(
        long reportId,
        String reportName,
        String kind,
        List<ReportSqlParam> params
) {
}
