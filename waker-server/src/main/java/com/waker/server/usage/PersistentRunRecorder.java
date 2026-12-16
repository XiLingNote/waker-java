package com.waker.server.usage;

import com.waker.runtime.agent.RunRecorder;
import com.waker.server.model.ModelCatalogService;
import com.waker.storage.run.RunRecord;
import com.waker.storage.run.RunRepository;
import com.waker.storage.run.RunTokenUsage;
import com.waker.storage.thread.ThreadMetaJsonHelper;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Persists runtime agent runs into {@link RunRepository} (JDBC or InMemory), ensuring the parent
 * {@code threads_meta} row exists to satisfy the V001 foreign-key constraint on {@code runs.thread_id}.
 */
@Component
public final class PersistentRunRecorder implements RunRecorder {

    private static final Logger log = LoggerFactory.getLogger(PersistentRunRecorder.class);
    private static final int MAX_RUN_ID_LEN = 64;
    private static final int MAX_THREAD_ID_LEN = 128;
    private static final int MAX_USER_ID_LEN = 64;
    private static final int MAX_MODEL_NAME_LEN = 128;
    private static final int MAX_ERROR_CODE_LEN = 64;
    private static final int MAX_ERROR_MSG_LEN = 2000;

    private final RunRepository runRepository;
    private final ObjectProvider<ThreadMetaRepository> threadMetaRepositoryProvider;
    private final ObjectProvider<ModelCatalogService> modelCatalogServiceProvider;

    public PersistentRunRecorder(
            RunRepository runRepository,
            ObjectProvider<ThreadMetaRepository> threadMetaRepositoryProvider,
            ObjectProvider<ModelCatalogService> modelCatalogServiceProvider) {
        this.runRepository = Objects.requireNonNull(runRepository, "runRepository must not be null");
        this.threadMetaRepositoryProvider = threadMetaRepositoryProvider;
        this.modelCatalogServiceProvider = modelCatalogServiceProvider;
    }

    @Override
    public void recordRun(RecordedRun run) {
        if (run == null) {
            return;
        }
        String runId = normalizeRunId(run.runId());
        String threadId = truncate(nonBlankOrDefault(run.threadId(), "session-default"), MAX_THREAD_ID_LEN);
        String userId = truncate(nonBlankOrDefault(run.userId(), "system"), MAX_USER_ID_LEN);
        String employeeId = nonBlankOrDefault(run.employeeId(), "general-assistant");
        String status = RunRepository.canonicalStatus(run.status());
        String modelName = resolveModelName(run.modelName());

        Instant now = Instant.now();
        Instant startedAt = run.startedAt() != null ? run.startedAt() : now;
        Instant finishedAt = run.finishedAt() != null ? run.finishedAt() : now;
        if (finishedAt.isBefore(startedAt)) {
            finishedAt = startedAt;
        }

        ensureThreadMetaExists(threadId, userId, employeeId, startedAt);

        RunTokenUsage usage = RunTokenUsage.of(
                run.inputTokens(),
                run.outputTokens(),
                run.cachedTokens(),
                run.totalTokens(),
                run.estimated(),
                run.lastContextTokens(),
                run.llmCalls());

        RunRecord record = new RunRecord(
                runId,
                threadId,
                userId,
                null,
                status,
                modelName == null ? null : truncate(modelName, MAX_MODEL_NAME_LEN),
                "{}",
                "{}",
                run.errorCode() == null ? null : truncate(run.errorCode().trim(), MAX_ERROR_CODE_LEN),
                run.errorMessage() == null ? null : truncate(run.errorMessage().trim(), MAX_ERROR_MSG_LEN),
                usage.toJson(),
                startedAt,
                finishedAt,
                startedAt,
                now);
        runRepository.upsert(record);
    }

    private void ensureThreadMetaExists(String threadId, String userId, String employeeId, Instant now) {
        ThreadMetaRepository threadMetaRepo =
                threadMetaRepositoryProvider == null ? null : threadMetaRepositoryProvider.getIfAvailable();
        if (threadMetaRepo == null) {
            return;
        }
        try {
            if (threadMetaRepo.findById(threadId).isPresent()) {
                return;
            }
            String metadataJson = ThreadMetaJsonHelper.isInternalSessionId(threadId) ? "{\"internal\":true}" : "{}";
            ThreadMetaRecord meta = new ThreadMetaRecord(
                    threadId, userId, null, "", employeeId, "idle", 0L, "{}", metadataJson, null, now, now);
            threadMetaRepo.create(meta);
        } catch (RuntimeException ex) {
            // Ignore race condition or duplicate key when another request provisioned the row concurrently
            log.debug("Skipped lazy threads_meta creation for threadId={}: {}", threadId, ex.getMessage());
        }
    }

    private String resolveModelName(String candidate) {
        if (candidate != null && !candidate.isBlank()) {
            return candidate.trim();
        }
        ModelCatalogService catalog =
                modelCatalogServiceProvider == null ? null : modelCatalogServiceProvider.getIfAvailable();
        if (catalog != null
                && catalog.defaultModel() != null
                && !catalog.defaultModel().isBlank()) {
            return catalog.defaultModel().trim();
        }
        return "default";
    }

    private static String normalizeRunId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        String trimmed = raw.trim();
        return trimmed.length() <= MAX_RUN_ID_LEN ? trimmed : trimmed.substring(0, MAX_RUN_ID_LEN);
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }
}
