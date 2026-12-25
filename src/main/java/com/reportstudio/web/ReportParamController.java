package com.reportstudio.web;

import com.reportstudio.model.ReportParamGroup;
import com.reportstudio.model.ReportSqlParam;
import com.reportstudio.service.ReportParamService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/report-params")
public class ReportParamController {
    private final ReportParamService params;

    public ReportParamController(ReportParamService params) {
        this.params = params;
    }

    @GetMapping
    public List<ReportParamGroup> list() {
        return params.list();
    }

    @PutMapping
    public ReportSqlParam update(@RequestBody ReportParamWriteRequest request) {
        return params.update(request.reportId(), request.name(), request.label(), request.type(),
                request.defaultValue(), request.options());
    }

    public record ReportParamWriteRequest(
            long reportId,
            String name,
            String label,
            String type,
            String defaultValue,
            String options
    ) {
    }
}
