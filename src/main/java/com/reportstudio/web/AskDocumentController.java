package com.reportstudio.web;

import com.reportstudio.ask.AskDocumentService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ask/documents")
public class AskDocumentController {
    private final AskDocumentService documents;

    public AskDocumentController(AskDocumentService documents) {
        this.documents = documents;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return documents.list();
    }

    @GetMapping("/search")
    public List<Map<String, Object>> search(@RequestParam(required = false) String q) {
        return documents.search(q);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return documents.get(id);
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> request) {
        return documents.save(request);
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> request) {
        request.put("id", id);
        return documents.save(request);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable String id) {
        documents.delete(id);
    }
}
