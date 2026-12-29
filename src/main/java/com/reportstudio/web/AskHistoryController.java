package com.reportstudio.web;

import com.reportstudio.ask.AskEvalService;
import com.reportstudio.ask.AskHistoryService;
import org.springframework.web.bind.annotation.DeleteMapping;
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
@RequestMapping("/api/ask")
public class AskHistoryController {
    private final AskHistoryService history;
    private final AskEvalService eval;

    public AskHistoryController(AskHistoryService history, AskEvalService eval) {
        this.history = history;
        this.eval = eval;
    }

    @GetMapping("/conversations")
    public List<Map<String, Object>> conversations() {
        return history.listConversations();
    }

    @GetMapping("/conversations/{id}")
    public Map<String, Object> conversation(@PathVariable String id) {
        return history.getConversation(id);
    }

    @DeleteMapping("/conversations/{id}")
    public void deleteConversation(@PathVariable String id) {
        history.deleteConversation(id);
    }

    @PostMapping("/messages/{id}/feedback")
    public Map<String, Object> feedback(@PathVariable String id, @RequestBody Map<String, Object> request) {
        String feedback = request == null || request.get("feedback") == null ? "" : String.valueOf(request.get("feedback"));
        String note = request == null || request.get("note") == null ? null : String.valueOf(request.get("note"));
        return history.saveFeedback(id, feedback, note);
    }

    @GetMapping("/favorites")
    public List<Map<String, Object>> favorites() {
        return history.listFavorites();
    }

    @PostMapping("/favorites")
    public Map<String, Object> addFavorite(@RequestBody Map<String, Object> request) {
        String question = request == null || request.get("question") == null ? "" : String.valueOf(request.get("question"));
        return history.addFavorite(question);
    }

    @DeleteMapping("/favorites/{id}")
    public void deleteFavorite(@PathVariable String id) {
        history.deleteFavorite(id);
    }

    @GetMapping("/eval/cases")
    public List<Map<String, Object>> evalCases() {
        return eval.listCases();
    }

    @GetMapping("/eval/runs")
    public List<Map<String, Object>> evalRuns() {
        return eval.listRuns();
    }

    @GetMapping("/eval/runs/{id}")
    public Map<String, Object> evalRun(@PathVariable String id) {
        return eval.getRun(id);
    }

    @PostMapping("/eval/run")
    public Map<String, Object> runEval(@RequestParam(required = false) String engine) {
        return eval.run(engine);
    }

    @PostMapping("/eval/run-async")
    public Map<String, Object> runEvalAsync(@RequestParam(required = false) String engine) {
        return eval.runAsync(engine);
    }

    @PostMapping("/eval/compare")
    public Map<String, Object> compareEval(@RequestParam(defaultValue = "python") String engineA,
                                           @RequestParam(defaultValue = "java") String engineB) {
        return eval.compare(engineA, engineB);
    }
}
