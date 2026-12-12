package com.waker.server.usage;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.agent.RunUsageAccumulator;
import com.waker.server.auth.AuthContext;
import com.waker.server.model.ModelCatalogService;
import com.waker.server.workspace.ThreadWorkspaceAccessService;
import com.waker.storage.run.RunRecord;
import com.waker.storage.run.RunRepository;
import com.waker.storage.run.RunTokenUsage;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints powering the DeerFlow-inspired Token Usage Dashboard, per-thread token & context-window
 * meter, and workspace file diff inspector:
 * <ul>
 *   <li>{@code GET /api/console/usage?days=7|30}</li>
 *   <li>{@code GET /api/console/runs?page=1&size=20&status=...}</li>
 *   <li>{@code GET /api/threads/{threadId}/usage}</li>
 *   <li>{@code GET /api/threads/{threadId}/changes}</li>
 * </ul>
 */
@RestController
public final class ConsoleUsageController {

    private static final int DEFAULT_PERIOD_DAYS = 7;
    private static final int MAX_PERIOD_DAYS = 90;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_CONTEXT_WINDOW = 128_000;
    private static final String AGENT_STATE_KEY = "agent_state";
    private static final String MEMORY_MESSAGES_KEY = "memory_messages";

    private final RunRepository runRepository;
    private final ThreadWorkspaceAccessService workspaceAccessService;
    private final WorkspaceChangesService workspaceChangesService;
    private final ModelCatalogService modelCatalogService;
    private final ObjectProvider<ThreadMetaRepository> threadMetaRepositoryProvider;
    private final ObjectProvider<AgentStateStore> agentStateStoreProvider;

    public ConsoleUsageController(
            RunRepository runRepository,
            ThreadWorkspaceAccessService workspaceAccessService,
            WorkspaceChangesService workspaceChangesService,
            ModelCatalogService modelCatalogService,
            ObjectProvider<ThreadMetaRepository> threadMetaRepositoryProvider,
            ObjectProvider<AgentStateStore> agentStateStoreProvider) {
        this.runRepository = Objects.requireNonNull(runRepository, "runRepository must not be null");
        this.workspaceAccessService =
                Objects.requireNonNull(workspaceAccessService, "workspaceAccessService must not be null");
        this.workspaceChangesService =
                Objects.requireNonNull(workspaceChangesService, "workspaceChangesService must not be null");
        this.modelCatalogService = Objects.requireNonNull(modelCatalogService, "modelCatalogService must not be null");
        this.threadMetaRepositoryProvider = threadMetaRepositoryProvider;
        this.agentStateStoreProvider = agentStateStoreProvider;
    }

    @GetMapping("/api/console/usage")
    public Map<String, Object> getUsageSummary(
            @RequestParam(name = "days", defaultValue = "7") int days,
            @RequestParam(name = "tz_offset_minutes", defaultValue = "0") int tzOffsetMinutes) {
        String userId = AuthContext.requireCurrentUser().userId();
        if (days < 1 || days > MAX_PERIOD_DAYS) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "days must be between 1 and " + MAX_PERIOD_DAYS);
        }
        int clampedOffset = Math.max(-720, Math.min(840, tzOffsetMinutes));
        ZoneOffset zoneOffset = ZoneOffset.ofTotalSeconds(clampedOffset * 60);

        Instant now = Instant.now();
        LocalDate today = now.atOffset(zoneOffset).toLocalDate();
        LocalDate startDate = today.minusDays(days - 1L);
        Instant since = startDate.atStartOfDay().toInstant(zoneOffset);

        List<RunRecord> runs = runRepository.listByUserSince(userId, since);

        Map<LocalDate, DailyBucket> dailyBuckets = new LinkedHashMap<>();
        for (int i = 0; i < days; i++) {
            LocalDate date = startDate.plusDays(i);
            dailyBuckets.put(date, new DailyBucket(date.toString()));
        }

        Map<String, ModelBucket> modelBuckets = new LinkedHashMap<>();
        long totalInput = 0L;
        long totalOutput = 0L;
        long totalCached = 0L;
        long totalTokens = 0L;
        long estimatedRuns = 0L;
        long matchedRuns = 0L;

        for (RunRecord run : runs) {
            Instant ts = run.effectiveTimestamp();
            if (ts == null) {
                continue;
            }
            LocalDate runDate = ts.atOffset(zoneOffset).toLocalDate();
            DailyBucket dayBucket = dailyBuckets.get(runDate);
            if (dayBucket == null) {
                continue;
            }

            RunTokenUsage usage = RunTokenUsage.parse(run.tokenUsageJson());
            matchedRuns++;
            totalInput += usage.inputTokens();
            totalOutput += usage.outputTokens();
            totalCached += usage.cachedTokens();
            totalTokens += usage.totalTokens();
            if (usage.estimated()) {
                estimatedRuns++;
            }

            dayBucket.add(usage);

            String modelKey = (run.modelName() == null || run.modelName().isBlank())
                    ? modelCatalogService.defaultModel()
                    : run.modelName().trim();
            modelBuckets.computeIfAbsent(modelKey, ModelBucket::new).add(usage);
        }

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("runs", matchedRuns);
        totals.put("input_tokens", totalInput);
        totals.put("output_tokens", totalOutput);
        totals.put("cached_tokens", totalCached);
        totals.put("total_tokens", totalTokens);
        totals.put("estimated_runs", estimatedRuns);

        List<Map<String, Object>> daily =
                dailyBuckets.values().stream().map(DailyBucket::toMap).toList();

        List<Map<String, Object>> models = modelBuckets.values().stream()
                .sorted(Comparator.comparingLong(ModelBucket::totalTokens)
                        .reversed()
                        .thenComparing(ModelBucket::modelName))
                .map(ModelBucket::toMap)
                .toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("period_days", days);
        response.put("totals", totals);
        response.put("daily", daily);
        response.put("models", models);
        return response;
    }

    @GetMapping("/api/console/runs")
    public Map<String, Object> listConsoleRuns(
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            @RequestParam(name = "status", required = false) String status) {
        String userId = AuthContext.requireCurrentUser().userId();
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        int offset = (safePage - 1) * safeSize;

        long total = runRepository.countByUser(userId, status);
        List<RunRecord> records = runRepository.listByUserPaged(userId, status, safeSize, offset);

        Map<String, ThreadMetaRecord> threadMetaLookup = loadThreadMetaMap(userId, records);

        List<Map<String, Object>> items = records.stream()
                .map(run -> toConsoleRunItem(run, threadMetaLookup.get(run.threadId())))
                .toList();

        boolean hasMore = ((long) offset + items.size()) < total;

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("items", items);
        response.put("total", total);
        response.put("page", safePage);
        response.put("size", safeSize);
        response.put("has_more", hasMore);
        return response;
    }

    @GetMapping("/api/threads/{threadId}/usage")
    public Map<String, Object> getThreadUsage(
            @PathVariable("threadId") String threadId,
            @RequestParam(name = "model_name", required = false) String requestedModelName) {
        String userId = AuthContext.requireCurrentUser().userId();
        String validThreadId = workspaceAccessService.validateThreadId(threadId);
        workspaceAccessService.checkReadableIfExists(validThreadId, userId);

        List<RunRecord> runs = runRepository.listByThreadAndUser(validThreadId, userId);
        long totalInput = 0L;
        long totalOutput = 0L;
        long totalCached = 0L;
        long totalTokens = 0L;
        boolean anyEstimated = false;
        boolean anyProviderReported = false;

        List<Map<String, Object>> runItems = new ArrayList<>(runs.size());
        for (RunRecord run : runs) {
            RunTokenUsage usage = RunTokenUsage.parse(run.tokenUsageJson());
            totalInput += usage.inputTokens();
            totalOutput += usage.outputTokens();
            totalCached += usage.cachedTokens();
            totalTokens += usage.totalTokens();
            if (usage.estimated()) {
                anyEstimated = true;
            } else if (usage.totalTokens() > 0L) {
                anyProviderReported = true;
            }
            runItems.add(toThreadRunSummary(run, usage));
        }

        RunRecord latestRun = runs.isEmpty() ? null : runs.get(0);
        RunTokenUsage latestUsage =
                latestRun == null ? RunTokenUsage.empty() : RunTokenUsage.parse(latestRun.tokenUsageJson());

        String effectiveModelName = resolveEffectiveModelName(requestedModelName, latestRun);
        int contextWindow = resolveContextWindow(effectiveModelName);

        ContextEstimate contextEstimate = estimateCurrentContextTokens(userId, validThreadId, latestUsage);
        double percentage = contextWindow > 0
                ? Math.min(100.0d, Math.round((contextEstimate.tokens() * 10000.0d) / contextWindow) / 100.0d)
                : 0.0d;

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("input_tokens", totalInput);
        totals.put("output_tokens", totalOutput);
        totals.put("cached_tokens", totalCached);
        totals.put("total_tokens", totalTokens);
        totals.put("estimated", anyEstimated || (!anyProviderReported && totalTokens > 0L));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("thread_id", validThreadId);
        response.put("model_name", effectiveModelName);
        response.put("context_window", contextWindow);
        response.put("context_tokens", contextEstimate.tokens());
        response.put("context_percentage", percentage);
        response.put("context_estimated", contextEstimate.estimated());
        response.put("runs_count", runs.size());
        response.put("totals", totals);
        response.put("latest_run", runItems.isEmpty() ? null : runItems.get(0));
        response.put("runs", runItems);
        return response;
    }

    @GetMapping("/api/threads/{threadId}/changes")
    public Map<String, Object> getThreadWorkspaceChanges(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        return workspaceChangesService.scanThreadChanges(threadId, userId);
    }

    private ContextEstimate estimateCurrentContextTokens(String userId, String threadId, RunTokenUsage latestUsage) {
        long stateTokens = estimateStateStoreTokens(userId, threadId);
        long runContextTokens = latestUsage.lastContextTokens();
        if (stateTokens > 0L && runContextTokens > 0L) {
            // If state was compacted so stateTokens is much smaller than historical runContextTokens,
            // prefer the live AgentStateStore estimate so the meter reflects compaction immediately.
            if (stateTokens < runContextTokens / 2L) {
                return new ContextEstimate(stateTokens, true);
            }
            return new ContextEstimate(Math.max(runContextTokens, stateTokens), latestUsage.estimated());
        }
        if (runContextTokens > 0L) {
            return new ContextEstimate(runContextTokens, latestUsage.estimated());
        }
        if (stateTokens > 0L) {
            return new ContextEstimate(stateTokens, true);
        }
        return new ContextEstimate(0L, true);
    }

    private long estimateStateStoreTokens(String userId, String threadId) {
        AgentStateStore stateStore = agentStateStoreProvider == null ? null : agentStateStoreProvider.getIfAvailable();
        if (stateStore == null) {
            return 0L;
        }
        for (String candidateUser : List.of(userId, "")) {
            String effectiveUser = candidateUser.isBlank() ? null : candidateUser;
            Optional<AgentState> stateOpt = stateStore.get(effectiveUser, threadId, AGENT_STATE_KEY, AgentState.class);
            if (stateOpt.isPresent()) {
                AgentState state = stateOpt.get();
                long tokens = RunUsageAccumulator.estimateTokensForMessages(state.getContext());
                if (state.getSummary() != null && !state.getSummary().isBlank()) {
                    tokens += RunUsageAccumulator.estimateTokensForText(state.getSummary());
                }
                return tokens;
            }
            List<Msg> legacy = stateStore.getList(effectiveUser, threadId, MEMORY_MESSAGES_KEY, Msg.class);
            if (legacy != null && !legacy.isEmpty()) {
                return RunUsageAccumulator.estimateTokensForMessages(legacy);
            }
        }
        return 0L;
    }

    private String resolveEffectiveModelName(String requestedModelName, RunRecord latestRun) {
        if (requestedModelName != null && !requestedModelName.isBlank()) {
            return requestedModelName.trim();
        }
        if (latestRun != null
                && latestRun.modelName() != null
                && !latestRun.modelName().isBlank()) {
            return latestRun.modelName().trim();
        }
        return modelCatalogService.defaultModel();
    }

    private int resolveContextWindow(String modelName) {
        if (modelName != null && !modelName.isBlank()) {
            for (ModelCatalogService.ModelInfo info : modelCatalogService.listModels()) {
                if (modelName.equals(info.name()) && info.contextWindow() > 0) {
                    return info.contextWindow();
                }
            }
        }
        return DEFAULT_CONTEXT_WINDOW;
    }

    private Map<String, ThreadMetaRecord> loadThreadMetaMap(String userId, List<RunRecord> runs) {
        ThreadMetaRepository metaRepo =
                threadMetaRepositoryProvider == null ? null : threadMetaRepositoryProvider.getIfAvailable();
        if (metaRepo == null || runs.isEmpty()) {
            return Map.of();
        }
        Map<String, ThreadMetaRecord> result = new HashMap<>();
        for (RunRecord run : runs) {
            String tid = run.threadId();
            if (tid != null && !result.containsKey(tid)) {
                metaRepo.findByIdAndUser(tid, userId).ifPresent(meta -> result.put(tid, meta));
            }
        }
        return result;
    }

    private Map<String, Object> toConsoleRunItem(RunRecord run, ThreadMetaRecord threadMeta) {
        RunTokenUsage usage = RunTokenUsage.parse(run.tokenUsageJson());
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("run_id", run.runId());
        item.put("thread_id", run.threadId());
        item.put("thread_title", threadMeta != null && threadMeta.title() != null ? threadMeta.title() : "");
        item.put(
                "employee_id",
                threadMeta != null
                                && threadMeta.agentName() != null
                                && !threadMeta.agentName().isBlank()
                        ? threadMeta.agentName()
                        : "general-assistant");
        item.put("status", RunRepository.canonicalStatus(run.status()));
        item.put("raw_status", run.status());
        item.put("model_name", run.modelName() != null ? run.modelName() : modelCatalogService.defaultModel());
        item.put("input_tokens", usage.inputTokens());
        item.put("output_tokens", usage.outputTokens());
        item.put("cached_tokens", usage.cachedTokens());
        item.put("total_tokens", usage.totalTokens());
        item.put("estimated", usage.estimated());
        item.put("duration_ms", run.durationMillis());
        item.put("started_at", formatInstant(run.startedAt()));
        item.put("finished_at", formatInstant(run.finishedAt()));
        item.put("created_at", formatInstant(run.createdAt()));
        item.put("error_message", run.errorMessage());
        return item;
    }

    private Map<String, Object> toThreadRunSummary(RunRecord run, RunTokenUsage usage) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("run_id", run.runId());
        item.put("status", RunRepository.canonicalStatus(run.status()));
        item.put("model_name", run.modelName() != null ? run.modelName() : modelCatalogService.defaultModel());
        item.put("input_tokens", usage.inputTokens());
        item.put("output_tokens", usage.outputTokens());
        item.put("cached_tokens", usage.cachedTokens());
        item.put("total_tokens", usage.totalTokens());
        item.put("last_context_tokens", usage.lastContextTokens());
        item.put("estimated", usage.estimated());
        item.put("duration_ms", run.durationMillis());
        item.put("started_at", formatInstant(run.startedAt()));
        item.put("finished_at", formatInstant(run.finishedAt()));
        item.put("error_message", run.errorMessage());
        return item;
    }

    private static String formatInstant(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS).toString();
    }

    private record ContextEstimate(long tokens, boolean estimated) {}

    private static final class DailyBucket {
        private final String date;
        private long runs;
        private long inputTokens;
        private long outputTokens;
        private long cachedTokens;
        private long totalTokens;

        private DailyBucket(String date) {
            this.date = date;
        }

        private void add(RunTokenUsage usage) {
            this.runs++;
            this.inputTokens += usage.inputTokens();
            this.outputTokens += usage.outputTokens();
            this.cachedTokens += usage.cachedTokens();
            this.totalTokens += usage.totalTokens();
        }

        private Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("date", date);
            out.put("runs", runs);
            out.put("input_tokens", inputTokens);
            out.put("output_tokens", outputTokens);
            out.put("cached_tokens", cachedTokens);
            out.put("total_tokens", totalTokens);
            return out;
        }
    }

    private static final class ModelBucket {
        private final String modelName;
        private long runs;
        private long inputTokens;
        private long outputTokens;
        private long cachedTokens;
        private long totalTokens;

        private ModelBucket(String modelName) {
            this.modelName = modelName;
        }

        private void add(RunTokenUsage usage) {
            this.runs++;
            this.inputTokens += usage.inputTokens();
            this.outputTokens += usage.outputTokens();
            this.cachedTokens += usage.cachedTokens();
            this.totalTokens += usage.totalTokens();
        }

        private long totalTokens() {
            return totalTokens;
        }

        private String modelName() {
            return modelName;
        }

        private Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("model_name", modelName);
            out.put("runs", runs);
            out.put("input_tokens", inputTokens);
            out.put("output_tokens", outputTokens);
            out.put("cached_tokens", cachedTokens);
            out.put("total_tokens", totalTokens);
            return out;
        }
    }
}
