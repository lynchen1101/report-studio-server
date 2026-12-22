package com.reportstudio.web;

import com.reportstudio.ask.AskDataService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/ask")
public class AskDataController {
    private final AskDataService askData;

    public AskDataController(AskDataService askData) {
        this.askData = askData;
    }

    @GetMapping("/catalog")
    public Map<String, Object> catalog() {
        return askData.catalog();
    }

    @PostMapping
    public Map<String, Object> ask(@RequestBody AskRequest request) {
        return askData.ask(request == null ? null : request.question());
    }

    public record AskRequest(String question) {
    }
}
