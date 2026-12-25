package com.reportstudio.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.ask.AskConversationService;
import com.reportstudio.ask.AskDataService;
import com.reportstudio.ask.AskExploreService;
import com.reportstudio.ask.AskQueryContext;
import com.reportstudio.ask.LlmClient;
import com.reportstudio.ask.LlmSettingsService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/ask")
public class AskDataController {
    private final AskDataService askData;
    private final AskExploreService explore;
    private final LlmSettingsService llmSettings;
    private final LlmClient llm;
    private final AskConversationService conversation;
    private final ObjectMapper mapper;

    public AskDataController(AskDataService askData, AskExploreService explore,
                             LlmSettingsService llmSettings, LlmClient llm, AskConversationService conversation,
                             ObjectMapper mapper) {
        this.askData = askData;
        this.explore = explore;
        this.llmSettings = llmSettings;
        this.llm = llm;
        this.conversation = conversation;
        this.mapper = mapper;
    }

    @GetMapping("/metadata/catalog")
    public Map<String, Object> metadataCatalog(@RequestParam(required = false) Long datasourceId,
                                               @RequestParam(required = false) String tenantId) {
        return withContext(datasourceId, tenantId, explore::catalog);
    }

    @GetMapping("/metadata/search")
    public Map<String, Object> metadataSearch(@RequestParam(required = false) String q,
                                              @RequestParam(required = false) Long datasourceId,
                                              @RequestParam(required = false) String tenantId) {
        return withContext(datasourceId, tenantId, () -> explore.search(q));
    }

    @GetMapping("/metadata/tables")
    public Map<String, Object> metadataTables(@RequestParam String schema,
                                              @RequestParam(required = false) String q,
                                              @RequestParam(required = false) Long datasourceId,
                                              @RequestParam(required = false) String tenantId) {
        return withContext(datasourceId, tenantId, () -> explore.tables(schema, q));
    }

    @GetMapping("/metadata/table")
    public Map<String, Object> metadataTable(@RequestParam String schema, @RequestParam String table,
                                             @RequestParam(required = false) Long datasourceId,
                                             @RequestParam(required = false) String tenantId) {
        return withContext(datasourceId, tenantId, () -> explore.table(schema, table));
    }

    @PostMapping("/sql")
    public Map<String, Object> previewSql(@RequestBody SqlRequest request) {
        Long datasourceId = request == null ? null : request.datasourceId();
        String tenantId = request == null ? null : request.tenantId();
        return withContext(datasourceId, tenantId, () -> explore.preview(request == null ? null : request.sql()));
    }

    @PostMapping("/sql/execute")
    public Map<String, Object> runSql(@RequestBody SqlRequest request) {
        Long datasourceId = request == null ? null : request.datasourceId();
        String tenantId = request == null ? null : request.tenantId();
        return withContext(datasourceId, tenantId,
                () -> explore.query(request == null ? null : request.sql(), request == null ? null : request.params()));
    }

    @GetMapping("/llm")
    public Map<String, Object> llm() {
        return llmSettings.view();
    }

    @GetMapping("/llm/runtime")
    public Map<String, Object> llmRuntime() {
        return llmSettings.runtime();
    }

    @PutMapping("/llm")
    public Map<String, Object> saveLlm(@RequestBody Map<String, Object> request) {
        return llmSettings.save(request);
    }

    @PostMapping("/llm/test")
    public Map<String, Object> testLlm(@RequestBody(required = false) Map<String, Object> request) {
        return llm.test(llmSettings.resolve(request));
    }

    @GetMapping("/catalog")
    public Map<String, Object> catalog() {
        return askData.catalog();
    }

    @PostMapping
    public Map<String, Object> ask(@RequestBody AskRequest request) {
        return conversation.answer(toTurn(request));
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody AskRequest request) {
        SseEmitter emitter = new SseEmitter(300_000L);
        AskConversationService.AskTurn turn = toTurn(request);
        AtomicBoolean finished = new AtomicBoolean(false);
        emitter.onTimeout(() -> {
            if (finished.compareAndSet(false, true)) {
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("message", "问数超时，请再试一次");
                try {
                    send(emitter, "error", error);
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.complete();
                }
            }
        });
        Thread worker = new Thread(() -> {
            try {
                Map<String, Object> answer = conversation.answer(turn, stage -> send(emitter, "stage", stage));
                if (finished.compareAndSet(false, true)) {
                    send(emitter, "result", answer);
                    emitter.complete();
                }
            } catch (Exception ex) {
                if (!finished.compareAndSet(false, true)) {
                    return;
                }
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("message", ex.getMessage() == null ? "问数失败" : ex.getMessage());
                try {
                    send(emitter, "error", error);
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.complete();
                }
            }
        }, "ask-stream");
        worker.setDaemon(true);
        worker.start();
        return emitter;
    }

    private static AskConversationService.AskTurn toTurn(AskRequest request) {
        if (request == null) {
            return new AskConversationService.AskTurn(null, null, null, List.of(), null, null, null, null, null);
        }
        return new AskConversationService.AskTurn(
                request.question(),
                request.semanticVersion(),
                request.conversationId(),
                request.history() == null ? List.of() : request.history(),
                request.clarification(),
                request.datasourceId(),
                request.tenantId(),
                request.confirmSql(),
                request.sql()
        );
    }

    private Map<String, Object> withContext(Long datasourceId, String tenantId, java.util.function.Supplier<Map<String, Object>> action) {
        AskQueryContext.apply(datasourceId, tenantId);
        try {
            return action.get();
        } finally {
            AskQueryContext.clear();
        }
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(mapper.writeValueAsString(data)));
        } catch (IOException ex) {
            throw new IllegalStateException("问数进度推送失败", ex);
        }
    }

    public record AskRequest(
            String question,
            String semanticVersion,
            String conversationId,
            List<AskConversationService.AskHistoryItem> history,
            AskConversationService.AskClarification clarification,
            Long datasourceId,
            String tenantId,
            Boolean confirmSql,
            String sql
    ) {
    }

    public record SqlRequest(String sql, Map<String, String> params, Long datasourceId, String tenantId) {
    }
}
