package com.reportstudio.web;

import com.reportstudio.ask.SemanticBindingAuditService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/semantic")
public class SemanticBindingAuditController {
    private final SemanticBindingAuditService audit;

    public SemanticBindingAuditController(SemanticBindingAuditService audit) {
        this.audit = audit;
    }

    @GetMapping("/binding-audit")
    public Map<String, Object> bindingAudit(
            @RequestParam(required = false) String version,
            @RequestParam(defaultValue = "true") boolean checkSchema
    ) {
        return audit.audit(version, checkSchema);
    }
}
