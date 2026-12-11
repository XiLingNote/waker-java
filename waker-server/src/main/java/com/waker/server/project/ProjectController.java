package com.waker.server.project;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.json.JsonUtils;
import com.waker.server.auth.AuthContext;
import com.waker.storage.memory.MemoryRecord;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.thread.ThreadMetaRecord;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for project workspaces, archive/restore, project threads, and project memory promotion.
 */
@RestController
@RequestMapping("/api/projects")
public final class ProjectController {

    private final ProjectService projectService;

    public ProjectController(ProjectService projectService) {
        this.projectService = Objects.requireNonNull(projectService, "projectService must not be null");
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody CreateProjectRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        ProjectRecord created = projectService.create(
                userId,
                request == null ? null : request.name(),
                request == null ? "" : request.description(),
                request == null ? "" : request.instructions(),
                request == null ? Map.of() : request.presentation());
        return ResponseEntity.status(HttpStatus.CREATED).body(toProjectResponse(created));
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(name = "status", required = false) String status) {
        String userId = AuthContext.requireCurrentUser().userId();
        List<Map<String, Object>> projects = projectService.list(userId, status).stream()
                .map(this::toProjectResponse)
                .toList();
        return Map.of("projects", projects);
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        AuthContext.requireCurrentUser();
        return Map.of(
                "instructions_max_bytes", projectService.properties().instructionsMaxBytes(),
                "trash_retention_days", projectService.properties().trashRetentionDays());
    }

    @GetMapping("/{projectId}")
    public Map<String, Object> get(@PathVariable("projectId") String projectId) {
        String userId = AuthContext.requireCurrentUser().userId();
        return toProjectResponse(projectService.requireOwned(projectId, userId));
    }

    @PatchMapping("/{projectId}")
    public Map<String, Object> patch(
            @PathVariable("projectId") String projectId, @RequestBody PatchProjectRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        ProjectRecord updated = projectService.patch(
                projectId,
                userId,
                request == null ? null : request.name(),
                request == null ? null : request.description(),
                request == null ? null : request.instructions(),
                request == null ? null : request.presentation());
        return toProjectResponse(updated);
    }

    @PostMapping("/{projectId}/archive")
    public Map<String, Object> archive(@PathVariable("projectId") String projectId) {
        String userId = AuthContext.requireCurrentUser().userId();
        return toProjectResponse(projectService.archive(projectId, userId));
    }

    @PostMapping("/{projectId}/restore")
    public Map<String, Object> restore(@PathVariable("projectId") String projectId) {
        String userId = AuthContext.requireCurrentUser().userId();
        return toProjectResponse(projectService.restore(projectId, userId));
    }

    @DeleteMapping("/{projectId}")
    public ResponseEntity<Void> delete(@PathVariable("projectId") String projectId) {
        String userId = AuthContext.requireCurrentUser().userId();
        projectService.delete(projectId, userId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{projectId}/threads")
    public List<Map<String, Object>> listThreads(
            @PathVariable("projectId") String projectId,
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        String userId = AuthContext.requireCurrentUser().userId();
        return projectService.listProjectThreads(projectId, userId, limit, offset).stream()
                .map(this::toThreadResponse)
                .toList();
    }

    @PatchMapping("/{projectId}/memory")
    public Map<String, Object> patchMemory(
            @PathVariable("projectId") String projectId, @RequestBody ProjectMemoryPatchRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        boolean enabled = request != null && Boolean.TRUE.equals(request.enabled());
        return toMemoryResponse(projectService.setProjectMemoryEnabled(projectId, userId, enabled));
    }

    @PostMapping("/{projectId}/memory/{factId}/promote-to-instructions")
    public Map<String, Object> promoteMemoryFactToInstructions(
            @PathVariable("projectId") String projectId,
            @PathVariable("factId") String factId,
            @RequestBody(required = false) ProjectMemoryPromoteRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        String expected = request == null ? null : request.expectedInstructions();
        ProjectService.ProjectMemoryPromotionResult result =
                projectService.promoteFactToInstructions(projectId, userId, factId, expected);
        return Map.of(
                "instructions", result.instructions(),
                "memory", toMemoryResponse(result.memory()));
    }

    private Map<String, Object> toProjectResponse(ProjectRecord p) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", p.id());
        map.put("name", p.name());
        map.put("description", p.description() == null ? "" : p.description());
        map.put("instructions", p.instructions() == null ? "" : p.instructions());
        map.put("presentation", projectService.extractPresentation(p));
        map.put("status", p.archived() ? "archived" : "active");
        map.put("memory_enabled", p.memoryEnabled());
        map.put("created_at", p.createdAt() == null ? "" : p.createdAt().toString());
        map.put("updated_at", p.updatedAt() == null ? "" : p.updatedAt().toString());
        return map;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> toThreadResponse(ThreadMetaRecord t) {
        Map<String, Object> meta = Map.of();
        if (t.metadataJson() != null && !t.metadataJson().isBlank()) {
            try {
                Map<String, Object> parsed = JsonUtils.fromJson(t.metadataJson(), Map.class);
                if (parsed != null) {
                    meta = parsed;
                }
            } catch (Exception ignored) {
                meta = Map.of();
            }
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("thread_id", t.threadId());
        map.put("display_name", t.title() == null || t.title().isBlank() ? null : t.title());
        map.put("created_at", t.createdAt() == null ? "" : t.createdAt().toString());
        map.put("updated_at", t.updatedAt() == null ? "" : t.updatedAt().toString());
        map.put("metadata", meta);
        return map;
    }

    private Map<String, Object> toMemoryResponse(ProjectService.ProjectMemoryView view) {
        List<Map<String, Object>> facts =
                view.facts().stream().map(this::toFactResponse).toList();
        return Map.of("enabled", view.enabled(), "facts", facts, "max_facts", view.maxFacts());
    }

    private Map<String, Object> toFactResponse(MemoryRecord fact) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", fact.id());
        map.put("content", fact.factText());
        map.put("source_thread_id", "");
        map.put("created_at", fact.createdAt() == null ? "" : fact.createdAt().toString());
        return map;
    }

    public record CreateProjectRequest(
            String name, String description, String instructions, Map<String, Object> presentation) {}

    public record PatchProjectRequest(
            String name, String description, String instructions, Map<String, Object> presentation) {}

    public record ProjectMemoryPatchRequest(Boolean enabled) {}

    public record ProjectMemoryPromoteRequest(@JsonProperty("expected_instructions") String expectedInstructions) {}
}
