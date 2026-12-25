package com.reportstudio.service;

import com.reportstudio.model.ReportParamGroup;
import com.reportstudio.model.ReportSqlParam;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class ReportParamService {
    private final ReportParamSync params;

    public ReportParamService(ReportParamSync params) {
        this.params = params;
    }

    public List<ReportParamGroup> list() {
        return params.listGroups();
    }

    public ReportSqlParam update(long reportId, String name, String label, String type, String defaultValue, String options) {
        return params.updateMeta(reportId, name, label, type, defaultValue, options);
    }
}
