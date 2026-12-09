package com.reportstudio.model;

import java.util.List;

public record PreviewResult(ReportTemplate template, List<ChartView> charts) {
}
