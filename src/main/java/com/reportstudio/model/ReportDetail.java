package com.reportstudio.model;

public record ReportDetail(long id, String name, String description, ReportTemplate template, String updatedAt,
                           Long categoryId, String deletedAt) {
}
