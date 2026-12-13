package com.waker.server.workspace;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.server.auth.AuthContext;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.thread.ThreadMetaJsonHelper;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for cross-device user thread lifecycle governance ({@code /api/threads}):
 * metadata upsert, pinning, archiving, persistent thread goals, and manual context compaction.
 */
@RestController
@RequestMapping("/api/threads")
public final class ThreadController {

    private static final String DEFAULT_EMPLOYEE_ID = "general-assistant";
    private static final int MAX_TITLE_LENGTH = 512;
    private static final int MAX_EMPLOYEE_ID_LENGTH = 128;
    private static final int MAX_PREVIEW_LENGTH = 500;
    public static final int MAX_GOAL_OBJECTIVE_CHARS = 4000;
    private static final int DEFAULT_COMPACT_KEEP_RECENT = 6;
    private static final int MIN_COMPACT_KEEP_RECENT = 2;
    private static final int MAX_COMPACT_KEEP_RECENT = 50;
    private static final int MAX_COMPACT_FOCUS_CHARS = 1000;
    private static final int MAX_COMPACT_SUMMARY_CHARS = 3000;
    private static final int MAX_COMPACT_SUMMARY_PREVIEW_CHARS = 500;
    private static final String AGENT_STATE_KEY = "agent_state";
    private static final String MEMORY_MESSAGES_KEY = "memory_messages";

    private final ThreadMetaRepository threadMetaRepository;
    private final ThreadWorkspaceAccessService workspaceAccessService;
    private final ObjectProvider<ProjectRepository> projectRepositoryProvider;
    private final ObjectProvider<AgentStateStore> agentStateStoreProvider;
    private final ConcurrentHashMap<String, ReentrantLock> upsertLocks = new ConcurrentHashMap<>();

    public ThreadController(
            ThreadMetaRepository threadMetaRepository,
            ThreadWorkspaceAccessService workspaceAccessService,
            ObjectProvider<ProjectRepository> projectRepositoryProvider,
            ObjectProvider<AgentStateStore> agentStateStoreProvider) {
        this.threadMetaRepository =
                Objects.requireNonNull(threadMetaRepository, "threadMetaRepository must not be null");
        this.workspaceAccessService =
                Objects.requireNonNull(workspaceAccessService, "workspaceAccessService must not be null");
        this.projectRepositoryProvider =
                Objects.requireNonNull(projectRepositoryProvider, "projectRepositoryProvider must not be null");
        this.agentStateStoreProvider = agentStateStoreProvider;
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestParam(name = "project_id", required = false) String projectId,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "include_archived", defaultValue = "false") boolean includeArchived,
            @RequestParam(name = "archived_only", defaultValue = "false") boolean archivedOnly,
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        String userId = AuthContext.requireCurrentUser().userId();
        List<Map<String, Object>> threads =
                threadMetaRepository
                        .listByUserFiltered(userId, projectId, query, includeArchived, archivedOnly, limit, offset)
                        .stream()
                        .map(ThreadController::toThreadResponse)
                        .toList();
        return Map.of("threads", threads, "count", threads.size());
    }

    @GetMapping("/{threadId}/messages")
    public Map<String, Object> listMessages(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);
        workspaceAccessService.checkReadableIfExists(validThreadId, userId);

        AgentStateStore stateStore = agentStateStoreProvider == null ? null : agentStateStoreProvider.getIfAvailable();
        List<Msg> rawMessages = List.of();
        if (stateStore != null) {
            for (String candidateUser : List.of(userId, "")) {
                String effectiveUser = (candidateUser == null || candidateUser.isBlank()) ? null : candidateUser;
                Optional<AgentState> stateOpt =
                        stateStore.get(effectiveUser, validThreadId, AGENT_STATE_KEY, AgentState.class);
                if (stateOpt.isPresent()
                        && stateOpt.get().getContext() != null
                        && !stateOpt.get().getContext().isEmpty()) {
                    rawMessages = stateOpt.get().getContext();
                    break;
                }
                List<Msg> legacy = stateStore.getList(effectiveUser, validThreadId, MEMORY_MESSAGES_KEY, Msg.class);
                if (legacy != null && !legacy.isEmpty()) {
                    rawMessages = legacy;
                    break;
                }
            }
        }

        List<Map<String, Object>> outMessages = new ArrayList<>();
        int index = 0;
        for (Msg msg : rawMessages) {
            if (msg == null || msg.getRole() == null) {
                continue;
            }
            if (msg.getRole() != MsgRole.USER && msg.getRole() != MsgRole.ASSISTANT) {
                continue;
            }
            String text = msg.getTextContent();
            if (text == null || text.isBlank()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            String msgId = msg.getId();
            item.put("id", (msgId == null || msgId.isBlank()) ? ("hist-" + validThreadId + "-" + index) : msgId);
            item.put("role", msg.getRole() == MsgRole.USER ? "user" : "assistant");
            item.put("content", text.trim());
            index++;
            outMessages.add(item);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("thread_id", validThreadId);
        response.put("messages", outMessages);
        response.put("count", outMessages.size());
        return response;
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
            Instant now = Instant.now();
            if (existingOpt.isPresent()) {
                ThreadMetaRecord existing = existingOpt.get();
                if (!Objects.equals(userId, existing.userId())) {
                    throw new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId);
                }

                String nextTitle = existing.title() == null ? "" : existing.title();
                if (payload.containsKey("title") && payload.get("title") != null) {
                    nextTitle = truncate(asString(payload.get("title")).trim(), MAX_TITLE_LENGTH);
                }

                Map<String, Object> meta = new LinkedHashMap<>(parseMetadata(existing.metadataJson()));
                String nextEmployeeId = resolveEmployeeId(existing, meta);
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

                meta.put("employee_id", nextEmployeeId);
                if (payload.containsKey("last_message_preview") && payload.get("last_message_preview") != null) {
                    meta.put(
                            "last_message_preview",
                            truncate(
                                    asString(payload.get("last_message_preview"))
                                            .trim(),
                                    MAX_PREVIEW_LENGTH));
                }
                applyPinnedAndArchivedFlags(meta, payload, now);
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
            applyPinnedAndArchivedFlags(meta, payload, now);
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

    @PostMapping("/{threadId}/pin")
    public Map<String, Object> pin(
            @PathVariable("threadId") String threadId, @RequestBody(required = false) Map<String, Object> body) {
        boolean pinned =
                body == null || !body.containsKey("pinned") || ThreadMetaJsonHelper.asBoolean(body.get("pinned"));
        return updateLifecycleFlag(threadId, "pinned", pinned);
    }

    @PostMapping("/{threadId}/unpin")
    public Map<String, Object> unpin(@PathVariable("threadId") String threadId) {
        return updateLifecycleFlag(threadId, "pinned", false);
    }

    @PostMapping("/{threadId}/archive")
    public Map<String, Object> archive(
            @PathVariable("threadId") String threadId, @RequestBody(required = false) Map<String, Object> body) {
        boolean archived =
                body == null || !body.containsKey("archived") || ThreadMetaJsonHelper.asBoolean(body.get("archived"));
        return updateLifecycleFlag(threadId, "archived", archived);
    }

    @PostMapping("/{threadId}/unarchive")
    public Map<String, Object> unarchive(@PathVariable("threadId") String threadId) {
        return updateLifecycleFlag(threadId, "archived", false);
    }

    @GetMapping("/{threadId}/goal")
    public Map<String, Object> getGoal(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);
        Optional<ThreadMetaRecord> existing = workspaceAccessService.checkReadableIfExists(validThreadId, userId);
        return toGoalResponse(
                validThreadId, existing.map(ThreadMetaRecord::goalStateJson).orElse(null));
    }

    @PutMapping("/{threadId}/goal")
    public Map<String, Object> setGoal(
            @PathVariable("threadId") String threadId, @RequestBody(required = false) Map<String, Object> body) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);
        String rawObjective = extractGoalObjective(body);
        if (rawObjective == null || rawObjective.trim().isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Goal objective must not be blank");
        }
        String objective = rawObjective.trim();
        if (rawObjective.length() > MAX_GOAL_OBJECTIVE_CHARS || objective.length() > MAX_GOAL_OBJECTIVE_CHARS) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Goal objective must not exceed " + MAX_GOAL_OBJECTIVE_CHARS + " characters");
        }

        ReentrantLock lock = upsertLocks.computeIfAbsent(validThreadId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            ThreadMetaRecord existing = workspaceAccessService.ensureOwnedThread(validThreadId, userId);
            Map<String, Object> prevGoal = parseMetadata(existing.goalStateJson());
            Instant now = Instant.now();
            String setAt = prevGoal.get("set_at") != null
                            && ThreadMetaJsonHelper.asBoolean(prevGoal.get("active"))
                            && !asString(prevGoal.get("set_at")).isBlank()
                    ? asString(prevGoal.get("set_at"))
                    : now.toString();

            Map<String, Object> goalState = new LinkedHashMap<>();
            goalState.put("active", true);
            goalState.put("objective", objective);
            goalState.put("set_at", setAt);
            goalState.put("updated_at", now.toString());

            String goalJson = JsonUtils.toJson(goalState);
            int affected = threadMetaRepository.updateGoalState(validThreadId, userId, goalJson);
            if (affected == 0) {
                throw new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId);
            }
            return toGoalResponse(validThreadId, goalJson);
        } finally {
            lock.unlock();
        }
    }

    @DeleteMapping("/{threadId}/goal")
    public Map<String, Object> clearGoal(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);
        ReentrantLock lock = upsertLocks.computeIfAbsent(validThreadId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Optional<ThreadMetaRecord> existing = workspaceAccessService.checkReadableIfExists(validThreadId, userId);
            if (existing.isPresent()) {
                threadMetaRepository.updateGoalState(validThreadId, userId, "{}");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("thread_id", validThreadId);
            out.put("cleared", true);
            out.put("active", false);
            out.put("objective", null);
            out.put("goal", null);
            return out;
        } finally {
            lock.unlock();
        }
    }

    @PostMapping("/{threadId}/compact")
    public Map<String, Object> compact(
            @PathVariable("threadId") String threadId, @RequestBody(required = false) Map<String, Object> body) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);
        int keepRecent = parseKeepRecent(body);
        String focus = parseCompactFocus(body);

        ReentrantLock lock = upsertLocks.computeIfAbsent(validThreadId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            ThreadMetaRecord existing = workspaceAccessService.ensureOwnedThread(validThreadId, userId);
            Instant now = Instant.now();

            CompactionResult compaction = compactAgentStateIfPresent(userId, validThreadId, keepRecent, focus);

            Map<String, Object> meta = new LinkedHashMap<>(parseMetadata(existing.metadataJson()));
            String employeeId = resolveEmployeeId(existing, meta);
            meta.put("employee_id", employeeId);

            int previousCount = parseInt(meta.get("compact_count"), 0);
            int nextCount = previousCount + 1;
            meta.put("compacted_at", now.toString());
            meta.put("compact_count", nextCount);

            Map<String, Object> compactionMeta = new LinkedHashMap<>();
            compactionMeta.put("compacted_at", now.toString());
            compactionMeta.put("compact_count", nextCount);
            compactionMeta.put("status", compaction.status());
            compactionMeta.put("state_trimmed", compaction.stateTrimmed());
            compactionMeta.put("original_messages", compaction.originalMessages());
            compactionMeta.put("retained_messages", compaction.retainedMessages());
            compactionMeta.put("removed_messages", compaction.removedMessages());
            if (!compaction.summary().isBlank()) {
                compactionMeta.put(
                        "summary_preview", truncate(compaction.summary(), MAX_COMPACT_SUMMARY_PREVIEW_CHARS));
            }
            if (!focus.isBlank()) {
                compactionMeta.put("focus", focus);
            }
            meta.put("compaction", compactionMeta);

            threadMetaRepository.updateMetadata(
                    validThreadId, userId, existing.title(), employeeId, existing.projectId(), JsonUtils.toJson(meta));

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("thread_id", validThreadId);
            response.put("compacted", true);
            response.put("status", compaction.status());
            response.put("state_trimmed", compaction.stateTrimmed());
            response.put("original_messages", compaction.originalMessages());
            response.put("retained_messages", compaction.retainedMessages());
            response.put("removed_messages", compaction.removedMessages());
            response.put("summary", compaction.summary());
            response.put("compacted_at", now.toString());
            response.put("compact_count", nextCount);
            response.put("message", compaction.message());
            return response;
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

    private Map<String, Object> updateLifecycleFlag(String threadId, String flagKey, boolean flagValue) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);

        ReentrantLock lock = upsertLocks.computeIfAbsent(validThreadId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            ThreadMetaRecord existing = workspaceAccessService.requireOwnedThread(validThreadId, userId);
            Map<String, Object> meta = new LinkedHashMap<>(parseMetadata(existing.metadataJson()));
            String employeeId = resolveEmployeeId(existing, meta);
            meta.put("employee_id", employeeId);

            Instant now = Instant.now();
            applyPinnedAndArchivedFlags(meta, Map.of(flagKey, flagValue), now);

            threadMetaRepository.updateMetadata(
                    validThreadId, userId, existing.title(), employeeId, existing.projectId(), JsonUtils.toJson(meta));

            ThreadMetaRecord updated = threadMetaRepository
                    .findByIdAndUser(validThreadId, userId)
                    .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId));
            return toThreadResponse(updated);
        } finally {
            lock.unlock();
        }
    }

    private CompactionResult compactAgentStateIfPresent(String userId, String threadId, int keepRecent, String focus) {
        AgentStateStore stateStore = agentStateStoreProvider == null ? null : agentStateStoreProvider.getIfAvailable();
        if (stateStore == null) {
            return new CompactionResult(
                    "compacted",
                    false,
                    0,
                    0,
                    0,
                    focus.isBlank() ? "" : "Focus: " + focus,
                    "已记录上下文压缩标记（当前会话尚无持久化消息上下文，保留 0 条消息）。");
        }

        for (String candidateUser : List.of(userId, "")) {
            String effectiveUser = (candidateUser == null || candidateUser.isBlank()) ? null : candidateUser;
            Optional<AgentState> stateOpt = stateStore.get(effectiveUser, threadId, AGENT_STATE_KEY, AgentState.class);
            if (stateOpt.isPresent()) {
                AgentState state = stateOpt.get();
                List<Msg> messages = state.getContext() == null ? List.of() : state.getContext();
                int originalCount = messages.size();
                if (originalCount <= keepRecent) {
                    String summary = state.getSummary() == null ? "" : state.getSummary();
                    if (!focus.isBlank()) {
                        summary = appendFocusNote(summary, focus);
                        AgentState updated = rebuildAgentState(state, summary, messages);
                        stateStore.save(effectiveUser, threadId, AGENT_STATE_KEY, updated);
                    }
                    return new CompactionResult(
                            "compacted",
                            false,
                            originalCount,
                            originalCount,
                            0,
                            summary,
                            "当前上下文较短，无需裁剪（保留全部 " + originalCount + " 条消息）。");
                }

                int splitIndex = findSafeSplitIndex(messages, keepRecent);
                if (splitIndex <= 0) {
                    String summary = state.getSummary() == null ? "" : state.getSummary();
                    return new CompactionResult(
                            "compacted",
                            false,
                            originalCount,
                            originalCount,
                            0,
                            summary,
                            "当前上下文均为连续工具调用链，为确保上下文完整保留全部 " + originalCount + " 条消息。");
                }

                List<Msg> removed = messages.subList(0, splitIndex);
                List<Msg> retained = new ArrayList<>(messages.subList(splitIndex, originalCount));
                String summary = buildCompactionSummary(state.getSummary(), removed, focus);

                AgentState compactedState = rebuildAgentState(state, summary, retained);
                stateStore.save(effectiveUser, threadId, AGENT_STATE_KEY, compactedState);

                int removedCount = removed.size();
                int retainedCount = retained.size();
                return new CompactionResult(
                        "compacted",
                        true,
                        originalCount,
                        retainedCount,
                        removedCount,
                        summary,
                        "上下文已压缩：归档 " + removedCount + " 条早期消息为摘要，保留最近 " + retainedCount + " 条消息。");
            }

            List<Msg> legacy = stateStore.getList(effectiveUser, threadId, MEMORY_MESSAGES_KEY, Msg.class);
            if (legacy != null && !legacy.isEmpty()) {
                int originalCount = legacy.size();
                if (originalCount <= keepRecent) {
                    return new CompactionResult(
                            "compacted",
                            false,
                            originalCount,
                            originalCount,
                            0,
                            focus.isBlank() ? "" : "Focus: " + focus,
                            "当前上下文较短，无需裁剪（保留全部 " + originalCount + " 条消息）。");
                }
                int splitIndex = findSafeSplitIndex(legacy, keepRecent);
                if (splitIndex <= 0) {
                    return new CompactionResult(
                            "compacted",
                            false,
                            originalCount,
                            originalCount,
                            0,
                            "",
                            "当前上下文均为连续工具调用链，保留全部 " + originalCount + " 条消息。");
                }
                List<Msg> removed = legacy.subList(0, splitIndex);
                List<Msg> retained = new ArrayList<>(legacy.subList(splitIndex, originalCount));
                String summary = buildCompactionSummary("", removed, focus);
                stateStore.save(effectiveUser, threadId, MEMORY_MESSAGES_KEY, retained);

                int removedCount = removed.size();
                int retainedCount = retained.size();
                return new CompactionResult(
                        "compacted",
                        true,
                        originalCount,
                        retainedCount,
                        removedCount,
                        summary,
                        "上下文已压缩：归档 " + removedCount + " 条早期消息为摘要，保留最近 " + retainedCount + " 条消息。");
            }
        }

        return new CompactionResult(
                "compacted",
                false,
                0,
                0,
                0,
                focus.isBlank() ? "" : "Focus: " + focus,
                "已记录上下文压缩标记（当前会话尚无已落盘上下文消息，保留 0 条消息）。");
    }

    private static int findSafeSplitIndex(List<Msg> messages, int keepRecent) {
        int total = messages.size();
        int splitIndex = Math.max(0, total - keepRecent);
        while (splitIndex > 0
                && messages.get(splitIndex) != null
                && messages.get(splitIndex).getRole() == MsgRole.TOOL) {
            splitIndex--;
        }
        return splitIndex;
    }

    private static AgentState rebuildAgentState(AgentState original, String summary, List<Msg> context) {
        AgentState.Builder builder = AgentState.builder()
                .sessionId(original.getSessionId())
                .userId(original.getUserId())
                .summary(summary)
                .context(context)
                .replyId(original.getReplyId())
                .curIter(original.getCurIter())
                .shutdownInterrupted(original.isShutdownInterrupted());
        if (original.getPermissionContext() != null) {
            builder.permissionContext(original.getPermissionContext());
        }
        if (original.getToolContext() != null) {
            builder.toolContext(original.getToolContext());
        }
        if (original.getTasksContext() != null) {
            builder.tasksContext(original.getTasksContext());
        }
        if (original.getPlanModeContext() != null) {
            builder.planModeContext(original.getPlanModeContext());
        }
        return builder.build();
    }

    private static String buildCompactionSummary(String previousSummary, List<Msg> removed, String focus) {
        StringBuilder sb = new StringBuilder();
        if (previousSummary != null && !previousSummary.isBlank()) {
            sb.append(truncate(previousSummary.trim(), 1200)).append("\n");
        }
        if (focus != null && !focus.isBlank()) {
            sb.append("Compaction Focus: ").append(focus.trim()).append("\n");
        }
        sb.append("Compacted earlier conversation (").append(removed.size()).append(" messages):\n");
        for (Msg msg : removed) {
            if (msg == null) {
                continue;
            }
            String text = msg.getTextContent();
            if (text == null || text.isBlank()) {
                continue;
            }
            String role = msg.getRole() == null ? "user" : msg.getRole().name().toLowerCase(Locale.ROOT);
            String singleLine = text.replaceAll("\\s+", " ").trim();
            if (singleLine.isEmpty()) {
                continue;
            }
            String line = "- [" + role + "] " + truncate(singleLine, 180) + "\n";
            if (sb.length() + line.length() > MAX_COMPACT_SUMMARY_CHARS) {
                break;
            }
            sb.append(line);
        }
        return truncate(sb.toString().trim(), MAX_COMPACT_SUMMARY_CHARS);
    }

    private static String appendFocusNote(String existingSummary, String focus) {
        if (existingSummary == null || existingSummary.isBlank()) {
            return "Compaction Focus: " + focus;
        }
        return truncate(existingSummary.trim() + "\nCompaction Focus: " + focus, MAX_COMPACT_SUMMARY_CHARS);
    }

    private static void applyPinnedAndArchivedFlags(
            Map<String, Object> meta, Map<String, Object> payload, Instant now) {
        if (payload.containsKey("pinned") && payload.get("pinned") != null) {
            boolean pinned = ThreadMetaJsonHelper.asBoolean(payload.get("pinned"));
            meta.put("pinned", pinned);
            if (pinned) {
                if (meta.get("pinned_at") == null
                        || asString(meta.get("pinned_at")).isBlank()) {
                    meta.put("pinned_at", now.toString());
                }
            } else {
                meta.remove("pinned_at");
            }
        }
        if (payload.containsKey("archived") && payload.get("archived") != null) {
            boolean archived = ThreadMetaJsonHelper.asBoolean(payload.get("archived"));
            meta.put("archived", archived);
            if (archived) {
                if (meta.get("archived_at") == null
                        || asString(meta.get("archived_at")).isBlank()) {
                    meta.put("archived_at", now.toString());
                }
            } else {
                meta.remove("archived_at");
            }
        }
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
        String source =
                meta.get("source") == null ? "" : asString(meta.get("source")).trim();
        String channelType = meta.get("channel_type") == null
                ? ""
                : asString(meta.get("channel_type")).trim();
        boolean pinned = ThreadMetaJsonHelper.asBoolean(meta.get("pinned"));
        boolean archived = ThreadMetaJsonHelper.asBoolean(meta.get("archived"));
        String pinnedAt = pinned && meta.get("pinned_at") != null ? asString(meta.get("pinned_at")) : null;
        String archivedAt = archived && meta.get("archived_at") != null ? asString(meta.get("archived_at")) : null;
        String compactedAt = meta.get("compacted_at") != null
                        && !asString(meta.get("compacted_at")).isBlank()
                ? asString(meta.get("compacted_at"))
                : null;
        int compactCount = parseInt(meta.get("compact_count"), 0);
        Map<String, Object> activeGoal = extractGoalObject(record.goalStateJson());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thread_id", record.threadId());
        out.put("title", record.title() == null ? "" : record.title());
        out.put("employee_id", employeeId);
        out.put("project_id", record.projectId());
        out.put("last_message_preview", preview);
        if (!source.isBlank()) {
            out.put("source", source);
        }
        if (!channelType.isBlank()) {
            out.put("channel_type", channelType);
        }
        out.put("pinned", pinned);
        out.put("pinned_at", pinnedAt);
        out.put("archived", archived);
        out.put("archived_at", archivedAt);
        out.put("goal", activeGoal);
        out.put("compacted_at", compactedAt);
        out.put("compact_count", compactCount);
        out.put(
                "created_at",
                record.createdAt() == null ? "" : record.createdAt().toString());
        out.put(
                "updated_at",
                record.updatedAt() == null ? "" : record.updatedAt().toString());
        return out;
    }

    private static Map<String, Object> toGoalResponse(String threadId, String goalStateJson) {
        Map<String, Object> activeGoal = extractGoalObject(goalStateJson);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thread_id", threadId);
        if (activeGoal == null) {
            out.put("active", false);
            out.put("objective", null);
            out.put("goal", null);
            return out;
        }
        out.put("active", true);
        out.put("objective", activeGoal.get("objective"));
        out.put("set_at", activeGoal.get("set_at"));
        out.put("updated_at", activeGoal.get("updated_at"));
        out.put("goal", activeGoal);
        return out;
    }

    private static Map<String, Object> extractGoalObject(String goalStateJson) {
        Optional<String> objectiveOpt = ThreadMetaJsonHelper.extractActiveGoalObjective(goalStateJson);
        if (objectiveOpt.isEmpty()) {
            return null;
        }
        Map<String, Object> raw = parseMetadata(goalStateJson);
        Map<String, Object> goal = new LinkedHashMap<>();
        goal.put("active", true);
        goal.put("objective", objectiveOpt.get());
        if (raw.get("set_at") != null && !asString(raw.get("set_at")).isBlank()) {
            goal.put("set_at", asString(raw.get("set_at")));
        }
        if (raw.get("updated_at") != null && !asString(raw.get("updated_at")).isBlank()) {
            goal.put("updated_at", asString(raw.get("updated_at")));
        }
        return goal;
    }

    private static String extractGoalObjective(Map<String, Object> body) {
        if (body == null) {
            return null;
        }
        Object raw = body.get("objective");
        if (raw == null) {
            raw = body.get("goal");
        }
        return raw == null ? null : String.valueOf(raw);
    }

    private static int parseKeepRecent(Map<String, Object> body) {
        if (body == null) {
            return DEFAULT_COMPACT_KEEP_RECENT;
        }
        Object raw = body.get("keep_recent");
        if (raw == null) {
            raw = body.get("keepRecent");
        }
        int parsed = parseInt(raw, DEFAULT_COMPACT_KEEP_RECENT);
        return Math.max(MIN_COMPACT_KEEP_RECENT, Math.min(parsed, MAX_COMPACT_KEEP_RECENT));
    }

    private static String parseCompactFocus(Map<String, Object> body) {
        if (body == null) {
            return "";
        }
        Object raw = body.get("focus");
        if (raw == null) {
            raw = body.get("instructions");
        }
        if (raw == null) {
            return "";
        }
        return truncate(String.valueOf(raw).trim(), MAX_COMPACT_FOCUS_CHARS);
    }

    private static int parseInt(Object raw, int fallback) {
        if (raw instanceof Number n) {
            return n.intValue();
        }
        if (raw instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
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

    private static Map<String, Object> parseMetadata(String metadataJson) {
        return ThreadMetaJsonHelper.parseJsonObject(metadataJson);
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

    private record CompactionResult(
            String status,
            boolean stateTrimmed,
            int originalMessages,
            int retainedMessages,
            int removedMessages,
            String summary,
            String message) {}
}
