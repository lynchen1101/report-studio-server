package com.reportstudio.model;

public record ReportSummary(long id, String name, String description, String updatedAt, Long categoryId, String deletedAt,
                             String kind, String entryPath) {
}
