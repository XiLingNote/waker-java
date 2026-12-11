package com.waker.server.project;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.knowledge.config.WakerKnowledgeProperties;
import com.waker.knowledge.memory.DeerMemService;
import com.waker.server.workspace.WorkspaceStorageProperties;
import com.waker.storage.memory.MemoryRecord;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Manages project workspaces, archive/restore lifecycle, project memory promotion, and {@code ProjectContext} prompt assembly.
 */
@Service
public final class ProjectService {

    private final ProjectRepository projectRepository;
    private final ProjectDocumentRepository projectDocumentRepository;
    private final ThreadMetaRepository threadMetaRepository;
    private final DeerMemService deerMemService;
    private final WorkspaceStorageProperties properties;
    private final int maxFactsPerScope;

    public ProjectService(
            ProjectRepository projectRepository,
            ProjectDocumentRepository projectDocumentRepository,
            ThreadMetaRepository threadMetaRepository,
            DeerMemService deerMemService,
            WorkspaceStorageProperties properties,
            ObjectProvider<WakerKnowledgeProperties> knowledgePropertiesProvider) {
        this.projectRepository = Objects.requireNonNull(projectRepository, "projectRepository must not be null");
        this.projectDocumentRepository =
                Objects.requireNonNull(projectDocumentRepository, "projectDocumentRepository must not be null");
        this.threadMetaRepository =
                Objects.requireNonNull(threadMetaRepository, "threadMetaRepository must not be null");
        this.deerMemService = Objects.requireNonNull(deerMemService, "deerMemService must not be null");
        this.properties = properties == null ? WorkspaceStorageProperties.defaults() : properties;
        WakerKnowledgeProperties kp =
                knowledgePropertiesProvider == null ? null : knowledgePropertiesProvider.getIfAvailable();
        this.maxFactsPerScope =
                kp != null ? kp.memory().maxFactsPerScope() : DeerMemService.DEFAULT_MAX_FACTS_PER_SCOPE;
    }

    public ProjectRecord create(
            String userId, String name, String description, String instructions, Map<String, Object> presentation) {
        String normalizedName = requireValidName(name);
        String normalizedInstructions = instructions == null ? "" : instructions;
        validateInstructionsSize(normalizedInstructions);
        Instant now = Instant.now();
        String id = UUID.randomUUID().toString();
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (presentation != null && !presentation.isEmpty()) {
            metadata.put("presentation", presentation);
        }
        ProjectRecord record = new ProjectRecord(
                id,
                userId,
                normalizedName,
                description == null ? "" : description.trim(),
                normalizedInstructions,
                false,
                true,
                JsonUtils.toJson(metadata),
                now,
                now);
        projectRepository.create(record);
        return record;
    }

    public List<ProjectRecord> list(String userId, String statusFilter) {
        Boolean archivedFilter = null;
        if ("active".equalsIgnoreCase(statusFilter)) {
            archivedFilter = Boolean.FALSE;
        } else if ("archived".equalsIgnoreCase(statusFilter)) {
            archivedFilter = Boolean.TRUE;
        }
        return projectRepository.listByUser(userId, archivedFilter);
    }

    public ProjectRecord requireOwned(String projectId, String userId) {
        return projectRepository
                .findByIdAndUser(projectId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Project not found: " + projectId));
    }

    public ProjectRecord requireOwnedActive(String projectId, String userId) {
        ProjectRecord project = requireOwned(projectId, userId);
        if (project.archived()) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Project is archived: " + projectId);
        }
        return project;
    }

    public ProjectRecord patch(
            String projectId,
            String userId,
            String name,
            String description,
            String instructions,
            Map<String, Object> presentation) {
        ProjectRecord existing = requireOwned(projectId, userId);
        String nextName = name == null ? existing.name() : requireValidName(name);
        String nextDesc = description == null ? existing.description() : description.trim();
        String nextInstructions = instructions == null ? existing.instructions() : instructions;
        validateInstructionsSize(nextInstructions);
        Map<String, Object> meta = parseMetadata(existing.metadataJson());
        if (presentation != null) {
            meta.put("presentation", presentation);
        }
        projectRepository.update(projectId, userId, nextName, nextDesc, nextInstructions, JsonUtils.toJson(meta));
        return requireOwned(projectId, userId);
    }

    public ProjectRecord archive(String projectId, String userId) {
        requireOwned(projectId, userId);
        projectRepository.updateArchived(projectId, userId, true);
        return requireOwned(projectId, userId);
    }

    public ProjectRecord restore(String projectId, String userId) {
        requireOwned(projectId, userId);
        projectRepository.updateArchived(projectId, userId, false);
        return requireOwned(projectId, userId);
    }

    public void delete(String projectId, String userId) {
        int deleted = projectRepository.delete(projectId, userId);
        if (deleted == 0) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Project not found: " + projectId);
        }
    }

    public List<ThreadMetaRecord> listProjectThreads(String projectId, String userId, int limit, int offset) {
        requireOwned(projectId, userId);
        return threadMetaRepository.listByProjectAndUser(projectId, userId, limit, offset);
    }

    public ProjectMemoryView getProjectMemory(String projectId, String userId) {
        ProjectRecord project = requireOwned(projectId, userId);
        List<MemoryRecord> facts = deerMemService.listProjectMemories(userId, projectId);
        return new ProjectMemoryView(project.memoryEnabled(), facts, maxFactsPerScope);
    }

    public ProjectMemoryView setProjectMemoryEnabled(String projectId, String userId, boolean enabled) {
        requireOwned(projectId, userId);
        projectRepository.updateMemoryEnabled(projectId, userId, enabled);
        return getProjectMemory(projectId, userId);
    }

    public ProjectMemoryView deleteProjectMemoryFact(String projectId, String userId, String factId) {
        requireOwned(projectId, userId);
        deerMemService.deleteMemory(userId, factId);
        return getProjectMemory(projectId, userId);
    }

    public ProjectMemoryPromotionResult promoteFactToInstructions(
            String projectId, String userId, String factId, String expectedInstructions) {
        ProjectRecord project = requireOwned(projectId, userId);
        String current = project.instructions() == null ? "" : project.instructions();
        if (expectedInstructions != null && !current.equals(expectedInstructions)) {
            throw new WakerException(ErrorCode.CONFLICT, "Project instructions changed concurrently");
        }
        List<MemoryRecord> facts = deerMemService.listProjectMemories(userId, projectId);
        MemoryRecord target = facts.stream()
                .filter(f -> factId.equals(f.id()))
                .findFirst()
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Project memory fact not found"));
        String appended = current.isBlank() ? "- " + target.factText() : current + "\n- " + target.factText();
        validateInstructionsSize(appended);
        projectRepository.updateInstructions(projectId, userId, appended);
        deerMemService.deleteMemory(userId, factId);
        return new ProjectMemoryPromotionResult(appended, getProjectMemory(projectId, userId));
    }

    /**
     * Builds the injected {@code ProjectContext} system prompt block for a thread belonging to a project.
     */
    public Optional<String> buildProjectContextPrompt(String projectId, String userId) {
        if (projectId == null || projectId.isBlank()) {
            return Optional.empty();
        }
        Optional<ProjectRecord> projectOpt = projectRepository.findByIdAndUser(projectId, userId);
        if (projectOpt.isEmpty() || projectOpt.get().archived()) {
            return Optional.empty();
        }
        ProjectRecord project = projectOpt.get();
        StringBuilder sb = new StringBuilder();
        sb.append("<project_context>\n");
        sb.append("Project: ").append(project.name()).append("\n");
        if (project.instructions() != null && !project.instructions().isBlank()) {
            sb.append("Instructions:\n").append(project.instructions().trim()).append("\n");
        }
        List<ProjectDocumentRecord> docs = projectDocumentRepository.listActiveByProject(projectId, userId, 20, 0);
        if (!docs.isEmpty()) {
            sb.append("Shelf Documents:\n");
            for (ProjectDocumentRecord doc : docs) {
                sb.append("- ").append(doc.name());
                if (doc.summary() != null && !doc.summary().isBlank()) {
                    sb.append(": ").append(doc.summary().trim());
                }
                sb.append("\n");
            }
        }
        if (project.memoryEnabled()) {
            List<MemoryRecord> facts = deerMemService.listProjectMemories(userId, projectId);
            if (!facts.isEmpty()) {
                sb.append("Project Memory:\n");
                for (MemoryRecord fact : facts.stream().limit(15).toList()) {
                    sb.append("- ").append(fact.factText()).append("\n");
                }
            }
        }
        sb.append("</project_context>");
        return Optional.of(sb.toString());
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> extractPresentation(ProjectRecord record) {
        Map<String, Object> meta = parseMetadata(record.metadataJson());
        Object presentation = meta.get("presentation");
        if (presentation instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
            return copy;
        }
        return Map.of();
    }

    public WorkspaceStorageProperties properties() {
        return properties;
    }

    private String requireValidName(String name) {
        if (name == null || name.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Project name must not be blank");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 128) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Project name exceeds 128 characters");
        }
        return trimmed;
    }

    private void validateInstructionsSize(String instructions) {
        int byteLen = instructions.getBytes(StandardCharsets.UTF_8).length;
        if (byteLen > properties.instructionsMaxBytes()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Project instructions exceed maximum size of " + properties.instructionsMaxBytes() + " bytes");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMetadata(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(json, Map.class);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    public record ProjectMemoryView(boolean enabled, List<MemoryRecord> facts, int maxFacts) {}

    public record ProjectMemoryPromotionResult(String instructions, ProjectMemoryView memory) {}
}
