package com.waker.server.memory;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.knowledge.memory.DeerMemService;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.memory.MemoryRecord;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
 * REST endpoints for DeerMem global/agent long-term memory and project-scoped memory with promotion.
 */
@RestController
@RequestMapping("/api")
public final class MemoryController {

    private final DeerMemService deerMemService;

    public MemoryController(DeerMemService deerMemService) {
        this.deerMemService = Objects.requireNonNull(deerMemService, "deerMemService must not be null");
    }

    @GetMapping("/memory")
    public Map<String, Object> listGlobalMemories(
            @RequestParam(name = "agent_name", defaultValue = "default") String agentName) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        List<MemoryResponse> items = deerMemService.listGlobalMemories(user.userId(), agentName).stream()
                .map(MemoryResponse::from)
                .toList();
        return Map.of("agent_name", agentName, "items", items, "facts", items);
    }

    @PostMapping("/memory")
    public MemoryResponse createGlobalMemory(@RequestBody CreateMemoryRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        double confidence = request.confidence() == null ? 0.85 : request.confidence();
        double boost = request.correctionBoost() == null ? 0.0 : request.correctionBoost();
        return MemoryResponse.from(deerMemService.addGlobalMemory(
                user.userId(), request.agentName(), request.factText(), confidence, boost));
    }

    @PatchMapping("/memory/{memoryId}")
    public MemoryResponse updateGlobalMemory(
            @PathVariable("memoryId") String memoryId, @RequestBody UpdateMemoryRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        return MemoryResponse.from(deerMemService.updateMemory(
                user.userId(), memoryId, request.factText(), request.confidence(), request.correctionBoost()));
    }

    @DeleteMapping("/memory/{memoryId}")
    public Map<String, Object> deleteGlobalMemory(@PathVariable("memoryId") String memoryId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        deerMemService.deleteMemory(user.userId(), memoryId);
        return Map.of("status", "deleted", "id", memoryId);
    }

    @GetMapping("/memory/markdown")
    public Map<String, Object> renderMarkdown(
            @RequestParam(name = "agent_name", defaultValue = "default") String agentName,
            @RequestParam(name = "project_id", required = false) String projectId,
            @RequestParam(name = "max_items", defaultValue = "20") int maxItems) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String markdown = deerMemService.renderMarkdownBlock(user.userId(), agentName, projectId, maxItems);
        return Map.of("agent_name", agentName, "markdown", markdown);
    }

    @GetMapping("/projects/{projectId}/memory")
    public Map<String, Object> listProjectMemories(@PathVariable("projectId") String projectId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        List<MemoryResponse> items = deerMemService.listProjectMemories(user.userId(), projectId).stream()
                .map(MemoryResponse::from)
                .toList();
        return Map.of("project_id", projectId, "items", items, "facts", items);
    }

    @PostMapping("/projects/{projectId}/memory")
    public MemoryResponse createProjectMemory(
            @PathVariable("projectId") String projectId, @RequestBody CreateMemoryRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        double confidence = request.confidence() == null ? 0.85 : request.confidence();
        double boost = request.correctionBoost() == null ? 0.0 : request.correctionBoost();
        return MemoryResponse.from(
                deerMemService.addProjectMemory(user.userId(), projectId, request.factText(), confidence, boost));
    }

    @PatchMapping("/projects/{projectId}/memory/{memoryId}")
    public MemoryResponse updateProjectMemory(
            @PathVariable("projectId") String projectId,
            @PathVariable("memoryId") String memoryId,
            @RequestBody UpdateMemoryRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        return MemoryResponse.from(deerMemService.updateMemory(
                user.userId(), memoryId, request.factText(), request.confidence(), request.correctionBoost()));
    }

    @DeleteMapping("/projects/{projectId}/memory/{memoryId}")
    public Map<String, Object> deleteProjectMemory(
            @PathVariable("projectId") String projectId, @PathVariable("memoryId") String memoryId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        deerMemService.deleteMemory(user.userId(), memoryId);
        return Map.of("status", "deleted", "project_id", projectId, "id", memoryId);
    }

    @PostMapping("/projects/{projectId}/memory/{memoryId}/promote")
    public MemoryResponse promoteProjectMemory(
            @PathVariable("projectId") String projectId,
            @PathVariable("memoryId") String memoryId,
            @RequestBody(required = false) PromoteMemoryRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String targetAgent = request == null ? "default" : request.agentName();
        return MemoryResponse.from(deerMemService.promoteToGlobal(user.userId(), projectId, memoryId, targetAgent));
    }

    public record CreateMemoryRequest(
            @JsonProperty("agent_name") @JsonAlias("agentName") String agentName,
            @JsonProperty("fact_text") @JsonAlias({"factText", "content"}) String factText,
            Double confidence,
            @JsonProperty("correction_boost") @JsonAlias("correctionBoost") Double correctionBoost) {}

    public record UpdateMemoryRequest(
            @JsonProperty("fact_text") @JsonAlias({"factText", "content"}) String factText,
            Double confidence,
            @JsonProperty("correction_boost") @JsonAlias("correctionBoost") Double correctionBoost) {}

    public record PromoteMemoryRequest(@JsonProperty("agent_name") @JsonAlias("agentName") String agentName) {}

    public record MemoryResponse(
            String id,
            @JsonProperty("user_id") String userId,
            @JsonProperty("agent_name") String agentName,
            @JsonProperty("project_id") String projectId,
            String scope,
            @JsonProperty("fact_text") String factText,
            double confidence,
            @JsonProperty("correction_boost") double correctionBoost,
            @JsonProperty("half_life_days") double halfLifeDays,
            @JsonProperty("last_accessed_at") Instant lastAccessedAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        static MemoryResponse from(MemoryRecord r) {
            return new MemoryResponse(
                    r.id(),
                    r.userId(),
                    r.agentName(),
                    r.projectId(),
                    r.scope(),
                    r.factText(),
                    r.confidence(),
                    r.correctionBoost(),
                    r.halfLifeDays(),
                    r.lastAccessedAt(),
                    r.createdAt(),
                    r.updatedAt());
        }
    }
}
