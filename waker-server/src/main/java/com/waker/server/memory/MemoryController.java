package com.waker.server.memory;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.knowledge.memory.DeerMemService;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.memory.MemoryRecord;
import java.time.Instant;
import java.util.LinkedHashMap;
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

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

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

    @GetMapping("/memory/export")
    public Map<String, Object> exportGlobalMemories(
            @RequestParam(name = "agent_name", required = false) String agentName) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        List<MemoryExportItem> items = deerMemService.exportGlobalMemories(user.userId(), agentName).stream()
                .map(MemoryExportItem::from)
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", 1);
        body.put("exported_at", Instant.now());
        body.put("user_id", user.userId());
        body.put("agent_name", (agentName == null || agentName.isBlank()) ? "all" : agentName.trim());
        body.put("count", items.size());
        body.put("items", items);
        body.put("facts", items);
        return body;
    }

    @PostMapping("/memory/import")
    public Map<String, Object> importGlobalMemories(@RequestBody(required = false) ImportMemoryRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        List<DeerMemService.ImportMemoryItem> rawItems = request.items() == null
                ? null
                : request.items().stream()
                        .map(item -> item == null
                                ? null
                                : new DeerMemService.ImportMemoryItem(
                                        item.agentName(),
                                        item.factText(),
                                        item.confidence(),
                                        item.correctionBoost(),
                                        item.halfLifeDays(),
                                        item.metadata()))
                        .toList();
        DeerMemService.ImportMemoryResult result =
                deerMemService.importGlobalMemories(user.userId(), request.mode(), request.agentName(), rawItems);
        List<MemoryResponse> responses =
                result.items().stream().map(MemoryResponse::from).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("mode", result.mode());
        body.put("deleted_count", result.deletedCount());
        body.put("imported_count", result.importedCount());
        body.put("total_count", result.totalCount());
        body.put("items", responses);
        return body;
    }

    @DeleteMapping("/memory")
    public Map<String, Object> clearGlobalMemories(
            @RequestParam(name = "agent_name", required = false) String agentName) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        int deleted = deerMemService.clearGlobalMemories(user.userId(), agentName);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "cleared");
        body.put("deleted_count", deleted);
        return body;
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

    public record ImportMemoryRequest(
            String mode,
            @JsonProperty("agent_name") @JsonAlias("agentName") String agentName,
            @JsonProperty("items") @JsonAlias("facts") List<ImportMemoryItemRequest> items) {}

    public record ImportMemoryItemRequest(
            @JsonProperty("agent_name") @JsonAlias("agentName") String agentName,
            @JsonProperty("fact_text") @JsonAlias({"factText", "content", "fact"}) String factText,
            Double confidence,
            @JsonProperty("correction_boost") @JsonAlias("correctionBoost") Double correctionBoost,
            @JsonProperty("half_life_days") @JsonAlias("halfLifeDays") Double halfLifeDays,
            Map<String, Object> metadata) {}

    public record MemoryExportItem(
            String id,
            @JsonProperty("agent_name") String agentName,
            @JsonProperty("fact_text") String factText,
            double confidence,
            @JsonProperty("correction_boost") double correctionBoost,
            @JsonProperty("half_life_days") double halfLifeDays,
            Map<String, Object> metadata,
            @JsonProperty("last_accessed_at") Instant lastAccessedAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        static MemoryExportItem from(MemoryRecord r) {
            return new MemoryExportItem(
                    r.id(),
                    r.agentName(),
                    r.factText(),
                    r.confidence(),
                    r.correctionBoost(),
                    r.halfLifeDays(),
                    parseMetadata(r.metadataJson()),
                    r.lastAccessedAt(),
                    r.createdAt(),
                    r.updatedAt());
        }
    }

    private static Map<String, Object> parseMetadata(String metadataJson) {
        if (metadataJson == null || metadataJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(metadataJson, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            return Map.of();
        }
    }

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
