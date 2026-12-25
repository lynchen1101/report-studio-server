package com.reportstudio.web;

import com.reportstudio.ask.AskRetrieveService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ask/sql-examples")
public class AskExampleController {
    private final AskRetrieveService examples;

    public AskExampleController(AskRetrieveService examples) {
        this.examples = examples;
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false, defaultValue = "false") boolean reviewed) {
        return examples.listExamples(reviewed);
    }

    @PostMapping("/{id}/review")
    public Map<String, Object> review(@PathVariable String id, @RequestBody(required = false) Map<String, Object> request) {
        Object value = request == null ? null : request.getOrDefault("reviewed", request.get("approved"));
        boolean reviewed = value instanceof Boolean flag ? flag : Boolean.parseBoolean(String.valueOf(value));
        return examples.reviewExample(id, reviewed);
    }
}
