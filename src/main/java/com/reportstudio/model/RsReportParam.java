package com.reportstudio.model;

import java.time.Instant;

public record RsReportParam(
        long id,
        String paramCode,
        String paramName,
        String paramValue,
        String createdBy,
        String updatedBy,
        Instant createdAt,
        Instant updatedAt
) {
}