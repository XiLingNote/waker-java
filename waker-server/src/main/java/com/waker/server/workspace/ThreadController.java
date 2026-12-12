package com.waker.server.workspace;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.server.auth.AuthContext;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for cross-device user thread metadata persistence ({@code /api/threads}).
 */
@RestController
@RequestMapping("/api/threads")
public final class ThreadController {

    private static final String DEFAULT_EMPLOYEE_ID = "general-assistant";
    private static final int MAX_TITLE_LENGTH = 512;
    private static final int MAX_EMPLOYEE_ID_LENGTH = 128;
    private static final int MAX_PREVIEW_LENGTH = 500;

    private final ThreadMetaRepository threadMetaRepository;
    private final ThreadWorkspaceAccessService workspaceAccessService;
    private final ObjectProvider<ProjectRepository> projectRepositoryProvider;
    private final ConcurrentHashMap<String, ReentrantLock> upsertLocks = new ConcurrentHashMap<>();

    public ThreadController(
            ThreadMetaRepository threadMetaRepository,
            ThreadWorkspaceAccessService workspaceAccessService,
            ObjectProvider<ProjectRepository> projectRepositoryProvider) {
        this.threadMetaRepository =
                Objects.requireNonNull(threadMetaRepository, "threadMetaRepository must not be null");
        this.workspaceAccessService =
                Objects.requireNonNull(workspaceAccessService, "workspaceAccessService must not be null");
        this.projectRepositoryProvider =
                Objects.requireNonNull(projectRepositoryProvider, "projectRepositoryProvider must not be null");
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestParam(name = "project_id", required = false) String projectId,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        String userId = AuthContext.requireCurrentUser().userId();
        List<Map<String, Object>> threads =
                threadMetaRepository.listByUserFiltered(userId, projectId, query, limit, offset).stream()
                        .map(ThreadController::toThreadResponse)
                        .toList();
        return Map.of("threads", threads, "count", threads.size());
    }

    @PutMapping("/{threadId}")
    public Map<String, Object> upsert(
            @PathVariable("threadId") String threadId, @RequestBody(required = false) Map<String, Object> body) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);
        Map<String, Object> payload = body == null ? Map.of() : body;

        ReentrantLock lock = upsertLocks.computeIfAbsent(validThreadId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Optional<ThreadMetaRecord> existingOpt = threadMetaRepository.findById(validThreadId);
            if (existingOpt.isPresent()) {
                ThreadMetaRecord existing = existingOpt.get();
                if (!Objects.equals(userId, existing.userId())) {
                    throw new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId);
                }

                String nextTitle = existing.title() == null ? "" : existing.title();
                if (payload.containsKey("title") && payload.get("title") != null) {
                    nextTitle = truncate(asString(payload.get("title")).trim(), MAX_TITLE_LENGTH);
                }

                String nextEmployeeId = resolveEmployeeId(existing, parseMetadata(existing.metadataJson()));
                if (payload.containsKey("employee_id") && payload.get("employee_id") != null) {
                    String candidate = asString(payload.get("employee_id")).trim();
                    if (!candidate.isEmpty()) {
                        nextEmployeeId = truncate(candidate, MAX_EMPLOYEE_ID_LENGTH);
                    }
                }

                String nextProjectId = existing.projectId();
                if (payload.containsKey("project_id")) {
                    String rawProject = asString(payload.get("project_id")).trim();
                    nextProjectId = rawProject.isEmpty() ? null : resolveOwnedProjectId(userId, rawProject);
                }

                Map<String, Object> meta = new LinkedHashMap<>(parseMetadata(existing.metadataJson()));
                meta.put("employee_id", nextEmployeeId);
                if (payload.containsKey("last_message_preview") && payload.get("last_message_preview") != null) {
                    meta.put(
                            "last_message_preview",
                            truncate(
                                    asString(payload.get("last_message_preview"))
                                            .trim(),
                                    MAX_PREVIEW_LENGTH));
                }
                String nextMetadataJson = JsonUtils.toJson(meta);

                threadMetaRepository.updateMetadata(
                        validThreadId, userId, nextTitle, nextEmployeeId, nextProjectId, nextMetadataJson);

                ThreadMetaRecord updated = threadMetaRepository
                        .findByIdAndUser(validThreadId, userId)
                        .orElseThrow(
                                () -> new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId));
                return toThreadResponse(updated);
            }

            String title = payload.get("title") == null
                    ? ""
                    : truncate(asString(payload.get("title")).trim(), MAX_TITLE_LENGTH);
            String employeeId = DEFAULT_EMPLOYEE_ID;
            if (payload.get("employee_id") != null) {
                String candidate = asString(payload.get("employee_id")).trim();
                if (!candidate.isEmpty()) {
                    employeeId = truncate(candidate, MAX_EMPLOYEE_ID_LENGTH);
                }
            }
            String projectId = null;
            if (payload.get("project_id") != null) {
                String rawProject = asString(payload.get("project_id")).trim();
                if (!rawProject.isEmpty()) {
                    projectId = resolveOwnedProjectId(userId, rawProject);
                }
            }

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("employee_id", employeeId);
            if (payload.get("last_message_preview") != null) {
                meta.put(
                        "last_message_preview",
                        truncate(asString(payload.get("last_message_preview")).trim(), MAX_PREVIEW_LENGTH));
            }
            Instant now = Instant.now();
            ThreadMetaRecord created = new ThreadMetaRecord(
                    validThreadId,
                    userId,
                    projectId,
                    title,
                    employeeId,
                    "idle",
                    0L,
                    "{}",
                    JsonUtils.toJson(meta),
                    null,
                    now,
                    now);
            threadMetaRepository.create(created);
            return toThreadResponse(created);
        } finally {
            lock.unlock();
        }
    }

    @DeleteMapping("/{threadId}")
    public Map<String, Object> delete(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);
        int affected = threadMetaRepository.softDelete(validThreadId, userId);
        if (affected == 0) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId);
        }
        return Map.of("deleted", true, "thread_id", validThreadId);
    }

    private String resolveOwnedProjectId(String userId, String projectId) {
        ProjectRepository projectRepository = projectRepositoryProvider.getIfAvailable();
        if (projectRepository == null) {
            return projectId;
        }
        return projectRepository.findByIdAndUser(projectId, userId).isPresent() ? projectId : null;
    }

    private static Map<String, Object> toThreadResponse(ThreadMetaRecord record) {
        Map<String, Object> meta = parseMetadata(record.metadataJson());
        String employeeId = resolveEmployeeId(record, meta);
        String preview = meta.get("last_message_preview") == null ? "" : asString(meta.get("last_message_preview"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thread_id", record.threadId());
        out.put("title", record.title() == null ? "" : record.title());
        out.put("employee_id", employeeId);
        out.put("project_id", record.projectId());
        out.put("last_message_preview", preview);
        out.put(
                "created_at",
                record.createdAt() == null ? "" : record.createdAt().toString());
        out.put(
                "updated_at",
                record.updatedAt() == null ? "" : record.updatedAt().toString());
        return out;
    }

    private static String resolveEmployeeId(ThreadMetaRecord record, Map<String, Object> meta) {
        String agentName = record.agentName();
        if (agentName != null && !agentName.isBlank() && !"default".equals(agentName)) {
            return agentName;
        }
        Object fromMeta = meta.get("employee_id");
        if (fromMeta != null && !asString(fromMeta).isBlank()) {
            return asString(fromMeta).trim();
        }
        return DEFAULT_EMPLOYEE_ID;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseMetadata(String metadataJson) {
        if (metadataJson == null || metadataJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(metadataJson, Map.class);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private static String asString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxLen);
    }
}
