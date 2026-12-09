package com.reportstudio.query;

import java.util.List;
import java.util.Map;

public interface ReportDatasetBean {
    List<Map<String, Object>> load(Map<String, String> params);
}
