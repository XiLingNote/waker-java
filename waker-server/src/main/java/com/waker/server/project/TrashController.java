package com.waker.server.project;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.server.auth.AuthContext;
import com.waker.storage.project.ProjectDocumentRecord;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for recoverable document trash ({@code /api/trash/**}).
 */
@RestController
@RequestMapping("/api/trash")
public final class TrashController {

    private final TrashService trashService;

    public TrashController(TrashService trashService) {
        this.trashService = Objects.requireNonNull(trashService, "trashService must not be null");
    }

    @GetMapping("/documents")
    public Map<String, Object> listDocuments(
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        String userId = AuthContext.requireCurrentUser().userId();
        TrashService.TrashListPage page = trashService.listTrashed(userId, limit, offset);
        List<Map<String, Object>> docs =
                page.documents().stream().map(TrashController::toTrashResponse).toList();
        return Map.of("documents", docs, "total", page.total(), "limit", page.limit(), "offset", page.offset());
    }

    @PostMapping("/documents/{documentId}/restore")
    public Map<String, Object> restoreDocument(
            @PathVariable("documentId") String documentId, @RequestBody(required = false) RestoreRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        TrashService.RestoreResult result =
                trashService.restore(documentId, userId, request == null ? null : request.projectId());
        return Map.of(
                "outcome", result.outcome(),
                "document", ProjectDocumentController.toDocumentResponse(result.document()));
    }

    @PostMapping("/documents/{documentId}/purge")
    public ResponseEntity<Void> purgeDocument(@PathVariable("documentId") String documentId) {
        String userId = AuthContext.requireCurrentUser().userId();
        trashService.purgeOne(documentId, userId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/purge")
    public Map<String, Object> purgeAll() {
        String userId = AuthContext.requireCurrentUser().userId();
        int purged = trashService.purgeAll(userId);
        return Map.of("purged", purged);
    }

    private static Map<String, Object> toTrashResponse(ProjectDocumentRecord r) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", r.id());
        map.put("name", r.name());
        map.put("size_bytes", r.sizeBytes());
        map.put("sha256", r.sha256());
        map.put("source_thread_id", r.sourceThreadId());
        map.put("source_kind", r.sourceKind());
        map.put("source_name", r.sourceName());
        map.put("created_at", r.createdAt() == null ? "" : r.createdAt().toString());
        map.put("updated_at", r.updatedAt() == null ? "" : r.updatedAt().toString());
        map.put("trashed_at", r.trashedAt() == null ? "" : r.trashedAt().toString());
        if (r.trashOriginProjectId() != null) {
            map.put(
                    "trash_origin",
                    Map.of(
                            "project_id",
                            r.trashOriginProjectId(),
                            "project_name",
                            r.trashOriginProjectName() == null ? "" : r.trashOriginProjectName()));
        } else {
            map.put("trash_origin", null);
        }
        return map;
    }

    public record RestoreRequest(@JsonProperty("project_id") String projectId) {}
}
