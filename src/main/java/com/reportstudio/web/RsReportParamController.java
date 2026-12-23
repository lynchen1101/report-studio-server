package com.reportstudio.web;

import com.reportstudio.model.RsReportParam;
import com.reportstudio.service.RsReportParamService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/report-params")
public class RsReportParamController {
    private final RsReportParamService params;

    public RsReportParamController(RsReportParamService params) {
        this.params = params;
    }

    @GetMapping
    public List<RsReportParam> list() {
        return params.list();
    }

    @PostMapping
    public RsReportParam create(@RequestBody ParamWriteRequest request) {
        return params.create(request.paramCode(), request.paramName(), request.paramValue());
    }

    @PutMapping("/{id}")
    public RsReportParam update(@PathVariable long id, @RequestBody ParamWriteRequest request) {
        return params.update(id, request.paramCode(), request.paramName(), request.paramValue());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        params.delete(id);
        return ResponseEntity.noContent().build();
    }

    public record ParamWriteRequest(String paramCode, String paramName, String paramValue) {
    }
}