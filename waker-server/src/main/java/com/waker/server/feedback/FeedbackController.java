package com.waker.server.feedback;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.server.auth.AuthContext;
import com.waker.storage.feedback.RunFeedbackRecord;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for run-level user feedback (thumbs up/down, comments, stats, deletion).
 */
@RestController
@RequestMapping("/api/threads/{threadId}/runs/{runId}/feedback")
public final class FeedbackController {

    private final FeedbackService feedbackService;

    public FeedbackController(FeedbackService feedbackService) {
        this.feedbackService = Objects.requireNonNull(feedbackService, "feedbackService must not be null");
    }

    @PutMapping
    public Map<String, Object> upsert(
            @PathVariable("threadId") String threadId,
            @PathVariable("runId") String runId,
            @RequestBody FeedbackRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        int rating = request == null || request.rating() == null ? 0 : request.rating();
        String comment = request == null ? null : request.comment();
        return toResponse(feedbackService.upsert(threadId, runId, userId, rating, comment));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(
            @PathVariable("threadId") String threadId,
            @PathVariable("runId") String runId,
            @RequestBody FeedbackRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        int rating = request == null || request.rating() == null ? 0 : request.rating();
        String messageId = request == null ? null : request.messageId();
        String comment = request == null ? null : request.comment();
        RunFeedbackRecord created = feedbackService.create(threadId, runId, userId, messageId, rating, comment);
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(created));
    }

    @GetMapping
    public Map<String, Object> list(@PathVariable("threadId") String threadId, @PathVariable("runId") String runId) {
        String userId = AuthContext.requireCurrentUser().userId();
        List<Map<String, Object>> items = feedbackService.list(threadId, runId, userId).stream()
                .map(this::toResponse)
                .toList();
        return Map.of("items", items, "total", items.size());
    }

    @GetMapping("/stats")
    public Map<String, Object> stats(@PathVariable("threadId") String threadId, @PathVariable("runId") String runId) {
        String userId = AuthContext.requireCurrentUser().userId();
        FeedbackService.FeedbackStats s = feedbackService.stats(threadId, runId, userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("run_id", s.runId());
        result.put("total", s.total());
        result.put("positive", s.positive());
        result.put("negative", s.negative());
        return result;
    }

    @DeleteMapping
    public ResponseEntity<Void> deleteForRun(
            @PathVariable("threadId") String threadId, @PathVariable("runId") String runId) {
        String userId = AuthContext.requireCurrentUser().userId();
        feedbackService.deleteForRun(threadId, runId, userId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{feedbackId}")
    public ResponseEntity<Void> deleteById(
            @PathVariable("threadId") String threadId,
            @PathVariable("runId") String runId,
            @PathVariable("feedbackId") String feedbackId) {
        String userId = AuthContext.requireCurrentUser().userId();
        feedbackService.deleteById(threadId, runId, feedbackId, userId);
        return ResponseEntity.noContent().build();
    }

    private Map<String, Object> toResponse(RunFeedbackRecord record) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", record.id());
        map.put("run_id", record.runId());
        map.put("thread_id", record.threadId());
        map.put("user_id", record.userId());
        map.put("message_id", record.messageId());
        map.put("rating", record.rating());
        map.put("comment", record.comment());
        map.put(
                "created_at",
                record.createdAt() == null ? "" : record.createdAt().toString());
        map.put(
                "updated_at",
                record.updatedAt() == null ? "" : record.updatedAt().toString());
        return map;
    }

    public record FeedbackRequest(@JsonProperty("message_id") String messageId, Integer rating, String comment) {}
}
