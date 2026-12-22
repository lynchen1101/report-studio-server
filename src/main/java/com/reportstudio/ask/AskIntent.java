package com.reportstudio.ask;

public record AskIntent(
        String question,
        String metricId,
        String period,
        boolean latestPeriod,
        String figureCode,
        String organizationCode,
        String groupBy,
        Integer topN,
        String startDate,
        String endDate,
        String measureHint
) {
}
