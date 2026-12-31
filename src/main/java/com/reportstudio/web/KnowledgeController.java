package com.reportstudio.web;

import com.reportstudio.ask.AskWikiService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {
    private final AskWikiService wiki;

    public KnowledgeController(AskWikiService wiki) {
        this.wiki = wiki;
    }

    @GetMapping("/search")
    public Map<String, Object> search(@RequestParam("q") String query,
                                     @RequestParam(required = false) String scope,
                                     @RequestParam(defaultValue = "6") int limit) {
        return wiki.search(query, scope, limit);
    }

    @GetMapping("/read")
    public Map<String, Object> read(@RequestParam("id") String id) {
        return wiki.read(id);
    }

    @GetMapping("/scopes")
    public Map<String, Object> scopes() {
        return Map.of("scopes", wiki.scopes(), "chunks", wiki.chunkCount());
    }
}
