package com.waker.server.subagent;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.subagent.SubagentBatchService;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.server.workspace.ThreadWorkspaceAccessService;
import com.waker.storage.subagent.SubagentBatchItemRecord;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for thread-scoped Subagent Batch orchestration ({@code /api/threads/{threadId}/subagent-batches}).
 */
@RestController
@RequestMapping("/api/threads/{threadId}/subagent-batches")
public final class SubagentBatchController {

    private static final MediaType MEDIA_TYPE_NDJSON = new MediaType("application", "x-ndjson", StandardCharsets.UTF_8);

    private final SubagentBatchService batchService;
    private final ThreadWorkspaceAccessService threadWorkspaceAccessService;

    public SubagentBatchController(
            SubagentBatchService batchService, ThreadWorkspaceAccessService threadWorkspaceAccessService) {
        this.batchService = Objects.requireNonNull(batchService, "batchService must not be null");
        this.threadWorkspaceAccessService =
                Objects.requireNonNull(threadWorkspaceAccessService, "threadWorkspaceAccessService must not be null");
    }

    @GetMapping
    public Map<String, Object> listBatches(
            @PathVariable("threadId") String threadId,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "offset", defaultValue = "0") int offset) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String validThreadId = threadWorkspaceAccessService.validateThreadId(threadId);
        threadWorkspaceAccessService.checkReadableIfExists(validThreadId, user.userId());

        List<Map<String, Object>> batches =
                batchService.listBatches(user.userId(), validThreadId, limit, offset).stream()
                        .map(view -> toBatchMap(view, false))
                        .toList();
        return Map.of("batches", batches, "total", batches.size());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createBatch(
            @PathVariable("threadId") String threadId, @RequestBody CreateSubagentBatchRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null || request.items() == null || request.items().isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "items must not be empty");
        }
        String validThreadId = threadWorkspaceAccessService
                .ensureOwnedThread(threadId, user.userId())
                .threadId();

        List<SubagentBatchService.CreateBatchItemSpec> specs = request.items().stream()
                .map(i -> new SubagentBatchService.CreateBatchItemSpec(
                        i.itemKey(), i.roleName(), i.modelName(), i.prompt(), i.dependsOn()))
                .toList();

        SubagentBatchService.BatchView created = batchService.createAndStartBatch(
                user.userId(),
                validThreadId,
                new SubagentBatchService.CreateBatchCommand(request.title(), request.maxConcurrency(), specs));
        return toBatchMap(created, true);
    }

    @GetMapping("/{batchId}")
    public Map<String, Object> getBatch(
            @PathVariable("threadId") String threadId, @PathVariable("batchId") String batchId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String validThreadId = threadWorkspaceAccessService.validateThreadId(threadId);
        threadWorkspaceAccessService.checkReadableIfExists(validThreadId, user.userId());

        return toBatchMap(batchService.getBatch(user.userId(), validThreadId, batchId), true);
    }

    @PostMapping("/{batchId}/pause")
    public Map<String, Object> pauseBatch(
            @PathVariable("threadId") String threadId, @PathVariable("batchId") String batchId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String validThreadId = threadWorkspaceAccessService.validateThreadId(threadId);
        threadWorkspaceAccessService.checkReadableIfExists(validThreadId, user.userId());

        return toBatchMap(batchService.pauseBatch(user.userId(), validThreadId, batchId), true);
    }

    @PostMapping("/{batchId}/resume")
    public Map<String, Object> resumeBatch(
            @PathVariable("threadId") String threadId, @PathVariable("batchId") String batchId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String validThreadId = threadWorkspaceAccessService.validateThreadId(threadId);
        threadWorkspaceAccessService.checkReadableIfExists(validThreadId, user.userId());

        return toBatchMap(batchService.resumeBatch(user.userId(), validThreadId, batchId), true);
    }

    @PostMapping("/{batchId}/cancel")
    public Map<String, Object> cancelBatch(
            @PathVariable("threadId") String threadId, @PathVariable("batchId") String batchId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String validThreadId = threadWorkspaceAccessService.validateThreadId(threadId);
        threadWorkspaceAccessService.checkReadableIfExists(validThreadId, user.userId());

        return toBatchMap(batchService.cancelBatch(user.userId(), validThreadId, batchId), true);
    }

    @PostMapping("/{batchId}/items/{itemId}/retry")
    public Map<String, Object> retryItem(
            @PathVariable("threadId") String threadId,
            @PathVariable("batchId") String batchId,
            @PathVariable("itemId") String itemId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String validThreadId = threadWorkspaceAccessService.validateThreadId(threadId);
        threadWorkspaceAccessService.checkReadableIfExists(validThreadId, user.userId());

        return toBatchMap(batchService.retryItem(user.userId(), validThreadId, batchId, itemId), true);
    }

    @GetMapping("/{batchId}/export")
    public ResponseEntity<byte[]> exportBatchJsonl(
            @PathVariable("threadId") String threadId, @PathVariable("batchId") String batchId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String validThreadId = threadWorkspaceAccessService.validateThreadId(threadId);
        threadWorkspaceAccessService.checkReadableIfExists(validThreadId, user.userId());

        String jsonl = batchService.exportBatchJsonl(user.userId(), validThreadId, batchId);
        String safeFile = "subagent-batch-" + batchId.replaceAll("[^A-Za-z0-9._-]", "_") + ".jsonl";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MEDIA_TYPE_NDJSON);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(safeFile, StandardCharsets.UTF_8)
                .build());
        return ResponseEntity.ok().headers(headers).body(jsonl.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> toBatchMap(SubagentBatchService.BatchView view, boolean includeItems) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", view.batch().id());
        map.put("thread_id", view.batch().threadId());
        map.put("run_id", view.batch().runId());
        map.put("title", view.title());
        map.put("status", view.batch().status());
        map.put("summary_text", view.batch().summaryText());
        map.put("max_concurrency", view.maxConcurrency());
        map.put("total_items", view.stats().totalItems());
        map.put("completed_items", view.stats().completedItems());
        map.put("failed_items", view.stats().failedItems());
        map.put("running_items", view.stats().runningItems());
        map.put("pending_items", view.stats().pendingItems());
        map.put("cancelled_items", view.stats().cancelledItems());
        map.put("created_at", view.batch().createdAt());
        map.put("updated_at", view.batch().updatedAt());
        if (includeItems) {
            map.put(
                    "items",
                    view.items().stream()
                            .map(SubagentBatchController::toItemMap)
                            .toList());
        }
        return map;
    }

    private static Map<String, Object> toItemMap(SubagentBatchItemRecord item) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", item.id());
        map.put("batch_id", item.batchId());
        map.put("item_key", item.itemKey());
        map.put("role_name", item.roleName());
        map.put("model_name", item.modelName());
        map.put("prompt", item.prompt());
        map.put("depends_on", SubagentBatchService.parseDependsOn(item.dependsOnJson()));
        map.put("status", item.status());
        map.put("result_summary", item.resultSummary() == null ? "" : item.resultSummary());
        map.put("error_message", item.errorMessage());
        map.put("started_at", item.startedAt());
        map.put("finished_at", item.finishedAt());
        map.put("created_at", item.createdAt());
        map.put("updated_at", item.updatedAt());
        return map;
    }

    public record CreateSubagentBatchRequest(
            String title,
            @JsonProperty("max_concurrency") @JsonAlias("maxConcurrency") Integer maxConcurrency,
            @JsonAlias("tasks") List<CreateSubagentBatchItemRequest> items) {}

    public record CreateSubagentBatchItemRequest(
            @JsonProperty("item_key") @JsonAlias({"itemKey", "task_key", "taskKey"}) String itemKey,
            @JsonProperty("role_name") @JsonAlias({"roleName", "role"}) String roleName,
            @JsonProperty("model_name") @JsonAlias({"modelName", "model"}) String modelName,
            String prompt,
            @JsonProperty("depends_on") @JsonAlias("dependsOn") List<String> dependsOn) {}
}
