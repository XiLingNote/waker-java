package com.waker.runtime.subagent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.agent.WakerSessionContextHook;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.subagent.SubagentBatchItemRecord;
import com.waker.storage.subagent.SubagentBatchRecord;
import com.waker.storage.subagent.SubagentBatchRepository;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.HarnessAgent;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

/**
 * Virtual-thread orchestrated Subagent Batch service supporting parallel DAG execution,
 * pause/resume/cancel lifecycle control, single-item failure retry, and JSONL export.
 *
 * <p>Uses {@link Executors#newVirtualThreadPerTaskExecutor()} with {@link ReentrantLock} and
 * {@link Semaphore} (zero {@code synchronized} blocks) for JDK 21 virtual-thread safety.
 */
public final class SubagentBatchService implements AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(SubagentBatchService.class);
    public static final int DEFAULT_MAX_CONCURRENCY = 3;
    public static final int MAX_ALLOWED_CONCURRENCY = 8;
    public static final int MAX_ITEMS_PER_BATCH = 50;
    public static final int MAX_TITLE_CHARS = 200;
    public static final int MAX_PROMPT_CHARS = 16_000;
    private static final int MAX_ERROR_CHARS = 1000;
    private static final long ITEM_LEASE_SECONDS = 600L;
    private static final String DEFAULT_ROLE_NAME = "general-assistant";
    private static final String DEPENDENCY_FAILED_PREFIX = "Dependency failed: ";

    @FunctionalInterface
    public interface SubagentItemExecutor {
        ItemExecutionOutput execute(
                SubagentBatchRecord batch, SubagentBatchItemRecord item, Map<String, String> dependencyOutputs);
    }

    public record ItemExecutionOutput(
            String resultSummary, List<Map<String, Object>> sources, Map<String, Object> artifacts) {

        public ItemExecutionOutput(String resultSummary) {
            this(resultSummary, List.of(), Map.of());
        }
    }

    public record CreateBatchItemSpec(
            String itemKey, String roleName, String modelName, String prompt, List<String> dependsOn) {}

    public record CreateBatchCommand(String title, Integer maxConcurrency, List<CreateBatchItemSpec> items) {}

    public record BatchStats(
            int totalItems,
            int completedItems,
            int failedItems,
            int runningItems,
            int pendingItems,
            int cancelledItems) {}

    public record BatchView(
            SubagentBatchRecord batch,
            String title,
            int maxConcurrency,
            BatchStats stats,
            List<SubagentBatchItemRecord> items) {}

    private static final class BatchControl {
        final ReentrantLock stateLock = new ReentrantLock();
        final AtomicBoolean paused = new AtomicBoolean(false);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean driverRunning = new AtomicBoolean(false);
        final AtomicBoolean rerunRequested = new AtomicBoolean(false);
        final CopyOnWriteArrayList<CompletableFuture<Void>> activeFutures = new CopyOnWriteArrayList<>();
    }

    private final SubagentBatchRepository repository;
    private final SubagentItemExecutor executor;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, BatchControl> controls = new ConcurrentHashMap<>();

    public SubagentBatchService(
            SubagentBatchRepository repository,
            DigitalEmployeeAgentFactory agentFactory,
            WakerLlmModelFactory modelFactory,
            String defaultEmployeeId,
            String defaultModel) {
        this(repository, defaultSubagentExecutor(agentFactory, modelFactory, defaultEmployeeId, defaultModel));
    }

    public SubagentBatchService(SubagentBatchRepository repository, SubagentItemExecutor executor) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
    }

    public BatchView createAndStartBatch(String userId, String threadId, CreateBatchCommand command) {
        requireNonBlank(userId, "userId");
        requireNonBlank(threadId, "threadId");
        if (command == null || command.items() == null || command.items().isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "items must not be empty");
        }
        if (command.items().size() > MAX_ITEMS_PER_BATCH) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "items exceeds maximum allowed count of " + MAX_ITEMS_PER_BATCH);
        }

        String title = normalizeTitle(command.title(), command.items().size());
        int maxConcurrency = clampConcurrency(command.maxConcurrency());

        List<NormalizedItemSpec> normalizedItems = validateAndNormalizeItems(command.items());
        validateDagAcyclic(normalizedItems);

        Instant now = Instant.now();
        String batchId =
                "batch-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String runId = "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("title", title);
        meta.put("max_concurrency", maxConcurrency);
        String acceptanceJson = JsonUtils.toJson(meta);

        SubagentBatchRecord batch = new SubagentBatchRecord(
                batchId,
                userId.trim(),
                threadId.trim(),
                runId,
                "running",
                "0/" + normalizedItems.size() + " completed",
                "{}",
                acceptanceJson,
                now,
                now);
        repository.createBatch(batch);

        List<SubagentBatchItemRecord> createdItems = new ArrayList<>(normalizedItems.size());
        for (int i = 0; i < normalizedItems.size(); i++) {
            NormalizedItemSpec spec = normalizedItems.get(i);
            Instant itemTs = now.plusMillis(i);
            SubagentBatchItemRecord itemRecord = new SubagentBatchItemRecord(
                    "bitem-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                    batchId,
                    spec.itemKey(),
                    spec.roleName(),
                    spec.modelName(),
                    spec.prompt(),
                    JsonUtils.toJson(spec.dependsOn()),
                    "pending",
                    null,
                    null,
                    "",
                    "[]",
                    "{}",
                    null,
                    null,
                    null,
                    itemTs,
                    itemTs);
            repository.createItem(itemRecord);
            createdItems.add(itemRecord);
        }

        BatchControl control = controlFor(batchId);
        control.paused.set(false);
        control.cancelled.set(false);
        scheduleDriver(batchId);

        return buildView(batch, createdItems);
    }

    public List<BatchView> listBatches(String userId, String threadId, int limit, int offset) {
        requireNonBlank(userId, "userId");
        requireNonBlank(threadId, "threadId");
        List<SubagentBatchRecord> batches =
                repository.listBatchesByThread(threadId.trim(), userId.trim(), limit, offset);
        List<BatchView> views = new ArrayList<>(batches.size());
        for (SubagentBatchRecord batch : batches) {
            List<SubagentBatchItemRecord> items = repository.listItems(batch.id());
            views.add(buildView(batch, items));
        }
        return List.copyOf(views);
    }

    public BatchView getBatch(String userId, String threadId, String batchId) {
        SubagentBatchRecord batch = requireOwnedBatch(userId, threadId, batchId);
        List<SubagentBatchItemRecord> items = repository.listItems(batch.id());
        return buildView(batch, items);
    }

    public BatchView pauseBatch(String userId, String threadId, String batchId) {
        SubagentBatchRecord batch = requireOwnedBatch(userId, threadId, batchId);
        BatchControl control = controlFor(batch.id());
        control.stateLock.lock();
        try {
            SubagentBatchRecord latest = requireOwnedBatch(userId, threadId, batchId);
            if ("completed".equals(latest.status()) || "cancelled".equals(latest.status())) {
                throw new WakerException(
                        ErrorCode.CONFLICT, "Cannot pause batch in terminal status: " + latest.status());
            }
            control.paused.set(true);
            List<SubagentBatchItemRecord> items = repository.listItems(latest.id());
            repository.updateBatchStatus(
                    latest.id(),
                    "paused",
                    buildSummaryText(items, "paused"),
                    latest.artifactsJson(),
                    latest.acceptanceJson());
            SubagentBatchRecord updated = repository.findBatch(latest.id()).orElse(latest);
            return buildView(updated, repository.listItems(latest.id()));
        } finally {
            control.stateLock.unlock();
        }
    }

    public BatchView resumeBatch(String userId, String threadId, String batchId) {
        SubagentBatchRecord batch = requireOwnedBatch(userId, threadId, batchId);
        BatchControl control = controlFor(batch.id());
        control.stateLock.lock();
        try {
            SubagentBatchRecord latest = requireOwnedBatch(userId, threadId, batchId);
            if ("cancelled".equals(latest.status())) {
                throw new WakerException(ErrorCode.CONFLICT, "Cannot resume a cancelled batch");
            }
            List<SubagentBatchItemRecord> items = repository.listItems(latest.id());
            boolean hasWork =
                    items.stream().anyMatch(item -> "pending".equals(item.status()) || "running".equals(item.status()));
            if (!hasWork && "completed".equals(latest.status())) {
                return buildView(latest, items);
            }
            control.paused.set(false);
            control.cancelled.set(false);
            repository.updateBatchStatus(
                    latest.id(),
                    "running",
                    buildSummaryText(items, "running"),
                    latest.artifactsJson(),
                    latest.acceptanceJson());
        } finally {
            control.stateLock.unlock();
        }
        scheduleDriver(batch.id());
        return getBatch(userId, threadId, batch.id());
    }

    public BatchView cancelBatch(String userId, String threadId, String batchId) {
        SubagentBatchRecord batch = requireOwnedBatch(userId, threadId, batchId);
        BatchControl control = controlFor(batch.id());
        control.stateLock.lock();
        try {
            SubagentBatchRecord latest = requireOwnedBatch(userId, threadId, batchId);
            control.cancelled.set(true);
            control.paused.set(false);
            for (CompletableFuture<Void> future : control.activeFutures) {
                future.cancel(true);
            }
            List<SubagentBatchItemRecord> items = repository.listItems(latest.id());
            for (SubagentBatchItemRecord item : items) {
                if ("pending".equals(item.status()) || "running".equals(item.status())) {
                    repository.markItemCancelled(item.id(), "Cancelled by user");
                }
            }
            List<SubagentBatchItemRecord> refreshed = repository.listItems(latest.id());
            repository.updateBatchStatus(
                    latest.id(),
                    "cancelled",
                    buildSummaryText(refreshed, "cancelled"),
                    latest.artifactsJson(),
                    latest.acceptanceJson());
            SubagentBatchRecord updated = repository.findBatch(latest.id()).orElse(latest);
            return buildView(updated, refreshed);
        } finally {
            control.stateLock.unlock();
        }
    }

    public BatchView retryItem(String userId, String threadId, String batchId, String itemId) {
        SubagentBatchRecord batch = requireOwnedBatch(userId, threadId, batchId);
        SubagentBatchItemRecord target = repository
                .findItem(itemId)
                .filter(i -> Objects.equals(i.batchId(), batch.id()))
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Batch item not found: " + itemId));

        BatchControl control = controlFor(batch.id());
        control.stateLock.lock();
        try {
            SubagentBatchItemRecord current = repository
                    .findItem(target.id())
                    .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Batch item not found: " + itemId));
            if (!"failed".equals(current.status()) && !"cancelled".equals(current.status())) {
                throw new WakerException(
                        ErrorCode.CONFLICT,
                        "Only failed or cancelled batch items can be retried (current status: "
                                + current.status()
                                + ")");
            }
            repository.resetItemForRetry(current.id());

            // Also reset downstream items that failed solely due to this item's failure
            List<SubagentBatchItemRecord> allItems = repository.listItems(batch.id());
            Set<String> resetKeys = new LinkedHashSet<>();
            resetKeys.add(current.itemKey());
            boolean changed = true;
            while (changed) {
                changed = false;
                for (SubagentBatchItemRecord item : allItems) {
                    if (resetKeys.contains(item.itemKey())) {
                        continue;
                    }
                    if ("failed".equals(item.status())
                            && item.errorMessage() != null
                            && item.errorMessage().startsWith(DEPENDENCY_FAILED_PREFIX)) {
                        List<String> deps = parseDependsOn(item.dependsOnJson());
                        if (deps.stream().anyMatch(resetKeys::contains)) {
                            repository.resetItemForRetry(item.id());
                            resetKeys.add(item.itemKey());
                            changed = true;
                        }
                    }
                }
            }

            control.cancelled.set(false);
            control.paused.set(false);
            SubagentBatchRecord latestBatch = repository.findBatch(batch.id()).orElse(batch);
            List<SubagentBatchItemRecord> refreshed = repository.listItems(batch.id());
            repository.updateBatchStatus(
                    batch.id(),
                    "running",
                    buildSummaryText(refreshed, "running"),
                    latestBatch.artifactsJson(),
                    latestBatch.acceptanceJson());
        } finally {
            control.stateLock.unlock();
        }
        scheduleDriver(batch.id());
        return getBatch(userId, threadId, batch.id());
    }

    public String exportBatchJsonl(String userId, String threadId, String batchId) {
        BatchView view = getBatch(userId, threadId, batchId);
        StringBuilder sb = new StringBuilder();
        for (SubagentBatchItemRecord item : view.items()) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("batch_id", view.batch().id());
            line.put("batch_title", view.title());
            line.put("batch_status", view.batch().status());
            line.put("thread_id", view.batch().threadId());
            line.put("item_id", item.id());
            line.put("item_key", item.itemKey());
            line.put("role_name", item.roleName());
            line.put("model_name", item.modelName());
            line.put("status", item.status());
            line.put("prompt", item.prompt());
            line.put("depends_on", parseDependsOn(item.dependsOnJson()));
            line.put("result_summary", item.resultSummary() == null ? "" : item.resultSummary());
            line.put("error_message", item.errorMessage());
            line.put(
                    "started_at",
                    item.startedAt() == null ? null : item.startedAt().toString());
            line.put(
                    "finished_at",
                    item.finishedAt() == null ? null : item.finishedAt().toString());
            line.put(
                    "created_at",
                    item.createdAt() == null ? null : item.createdAt().toString());
            line.put(
                    "updated_at",
                    item.updatedAt() == null ? null : item.updatedAt().toString());
            sb.append(JsonUtils.toJson(line)).append('\n');
        }
        return sb.toString();
    }

    private void scheduleDriver(String batchId) {
        BatchControl control = controlFor(batchId);
        if (!control.driverRunning.compareAndSet(false, true)) {
            control.rerunRequested.set(true);
            return;
        }
        TraceContext parentTrace = TraceContext.current();
        virtualExecutor.submit(() -> {
            try (TraceContext.Scope ignored = parentTrace.openScope()) {
                do {
                    control.rerunRequested.set(false);
                    driveBatchLoop(batchId, control);
                } while (control.rerunRequested.get() && !control.paused.get() && !control.cancelled.get());
            } catch (Throwable ex) {
                log.error("Unexpected error driving subagent batch {}", batchId, ex);
            } finally {
                control.driverRunning.set(false);
                if (control.rerunRequested.getAndSet(false) && !control.paused.get() && !control.cancelled.get()) {
                    scheduleDriver(batchId);
                }
            }
        });
    }

    private void driveBatchLoop(String batchId, BatchControl control) {
        SubagentBatchRecord batch = repository.findBatch(batchId).orElse(null);
        if (batch == null) {
            return;
        }
        int maxConcurrency = extractMaxConcurrency(batch.acceptanceJson());
        Semaphore concurrencyLimiter = new Semaphore(maxConcurrency);

        while (true) {
            if (control.cancelled.get()) {
                markRemainingCancelledAndFinalize(batchId, control);
                return;
            }
            if (control.paused.get()) {
                refreshBatchStatusIfNotTerminal(batchId, "paused");
                return;
            }

            List<SubagentBatchItemRecord> items = repository.listItems(batchId);
            Map<String, SubagentBatchItemRecord> byKey = new HashMap<>();
            for (SubagentBatchItemRecord item : items) {
                byKey.put(item.itemKey(), item);
            }

            List<SubagentBatchItemRecord> readyWave = new ArrayList<>();
            boolean cascadedFailure = false;

            for (SubagentBatchItemRecord item : items) {
                if (!"pending".equals(item.status())) {
                    continue;
                }
                List<String> deps = parseDependsOn(item.dependsOnJson());
                String failedDep = null;
                boolean allDepsCompleted = true;
                for (String depKey : deps) {
                    SubagentBatchItemRecord depItem = byKey.get(depKey);
                    if (depItem == null) {
                        failedDep = depKey;
                        break;
                    }
                    if ("failed".equals(depItem.status()) || "cancelled".equals(depItem.status())) {
                        failedDep = depKey;
                        break;
                    }
                    if (!"completed".equals(depItem.status())) {
                        allDepsCompleted = false;
                    }
                }
                if (failedDep != null) {
                    repository.markItemFailed(item.id(), DEPENDENCY_FAILED_PREFIX + failedDep);
                    cascadedFailure = true;
                } else if (allDepsCompleted) {
                    readyWave.add(item);
                }
            }

            if (cascadedFailure) {
                refreshBatchStatusIfNotTerminal(batchId, "running");
                continue;
            }

            if (readyWave.isEmpty()) {
                finalizeBatchIfDone(batchId, control);
                return;
            }

            SubagentBatchRecord currentBatch = repository.findBatch(batchId).orElse(batch);
            TraceContext parentTrace = TraceContext.current();
            List<CompletableFuture<Void>> waveFutures = new ArrayList<>(readyWave.size());

            for (SubagentBatchItemRecord item : readyWave) {
                if (control.paused.get() || control.cancelled.get()) {
                    break;
                }
                Map<String, String> depOutputs = collectDependencyOutputs(item, byKey);
                CompletableFuture<Void> future = CompletableFuture.runAsync(
                        () -> executeSingleItem(
                                currentBatch, item, depOutputs, control, concurrencyLimiter, parentTrace),
                        virtualExecutor);
                waveFutures.add(future);
                control.activeFutures.add(future);
            }

            for (CompletableFuture<Void> future : waveFutures) {
                try {
                    future.join();
                } catch (Exception ignored) {
                    // Cancellation/failure already persisted inside executeSingleItem or cancelBatch
                } finally {
                    control.activeFutures.remove(future);
                }
            }

            if (control.cancelled.get()) {
                markRemainingCancelledAndFinalize(batchId, control);
                return;
            }
            if (control.paused.get()) {
                refreshBatchStatusIfNotTerminal(batchId, "paused");
                return;
            }
            refreshBatchStatusIfNotTerminal(batchId, "running");
        }
    }

    private void executeSingleItem(
            SubagentBatchRecord batch,
            SubagentBatchItemRecord item,
            Map<String, String> depOutputs,
            BatchControl control,
            Semaphore concurrencyLimiter,
            TraceContext parentTrace) {
        boolean acquired = false;
        try (TraceContext.Scope ignored = parentTrace.openScope()) {
            concurrencyLimiter.acquire();
            acquired = true;

            if (control.cancelled.get()) {
                repository.markItemCancelled(item.id(), "Cancelled before start");
                return;
            }
            if (control.paused.get()) {
                return;
            }

            String leaseOwner = "vt-" + Thread.currentThread().threadId();
            int leased =
                    repository.acquireLease(item.id(), leaseOwner, Instant.now().plusSeconds(ITEM_LEASE_SECONDS));
            if (leased == 0) {
                return;
            }

            ItemExecutionOutput output = executor.execute(batch, item, depOutputs);
            if (control.cancelled.get() || Thread.currentThread().isInterrupted()) {
                repository.markItemCancelled(item.id(), "Cancelled during execution");
                return;
            }
            String summary = output == null || output.resultSummary() == null ? "" : output.resultSummary();
            String sourcesJson =
                    (output == null || output.sources() == null) ? "[]" : JsonUtils.toJson(output.sources());
            String artifactsJson =
                    (output == null || output.artifacts() == null) ? "{}" : JsonUtils.toJson(output.artifacts());
            repository.markItemCompleted(item.id(), summary, sourcesJson, artifactsJson);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            repository.markItemCancelled(item.id(), "Execution interrupted");
        } catch (Throwable ex) {
            if (control.cancelled.get() || Thread.currentThread().isInterrupted()) {
                repository.markItemCancelled(item.id(), "Cancelled during execution");
            } else {
                String msg = ex.getMessage() == null || ex.getMessage().isBlank()
                        ? ex.getClass().getSimpleName()
                        : ex.getMessage().trim();
                if (msg.length() > MAX_ERROR_CHARS) {
                    msg = msg.substring(0, MAX_ERROR_CHARS);
                }
                log.warn("Subagent batch item failed: batchId={} itemKey={}: {}", batch.id(), item.itemKey(), msg);
                repository.markItemFailed(item.id(), msg);
            }
        } finally {
            if (acquired) {
                concurrencyLimiter.release();
            }
        }
    }

    private void markRemainingCancelledAndFinalize(String batchId, BatchControl control) {
        control.stateLock.lock();
        try {
            List<SubagentBatchItemRecord> items = repository.listItems(batchId);
            for (SubagentBatchItemRecord item : items) {
                if ("pending".equals(item.status()) || "running".equals(item.status())) {
                    repository.markItemCancelled(item.id(), "Cancelled by user");
                }
            }
            SubagentBatchRecord latest = repository.findBatch(batchId).orElse(null);
            if (latest != null) {
                List<SubagentBatchItemRecord> refreshed = repository.listItems(batchId);
                repository.updateBatchStatus(
                        batchId,
                        "cancelled",
                        buildSummaryText(refreshed, "cancelled"),
                        latest.artifactsJson(),
                        latest.acceptanceJson());
            }
        } finally {
            control.stateLock.unlock();
        }
    }

    private void finalizeBatchIfDone(String batchId, BatchControl control) {
        control.stateLock.lock();
        try {
            SubagentBatchRecord latest = repository.findBatch(batchId).orElse(null);
            if (latest == null) {
                return;
            }
            List<SubagentBatchItemRecord> items = repository.listItems(batchId);
            BatchStats stats = computeStats(items);
            if (stats.pendingItems() > 0 || stats.runningItems() > 0) {
                return;
            }
            String finalStatus;
            if (control.cancelled.get()) {
                finalStatus = "cancelled";
            } else if (stats.failedItems() == 0 && stats.cancelledItems() == 0) {
                finalStatus = "completed";
            } else if (stats.completedItems() > 0) {
                finalStatus = "partial_failed";
            } else {
                finalStatus = "failed";
            }
            repository.updateBatchStatus(
                    batchId,
                    finalStatus,
                    buildSummaryText(items, finalStatus),
                    latest.artifactsJson(),
                    latest.acceptanceJson());
        } finally {
            control.stateLock.unlock();
        }
    }

    private void refreshBatchStatusIfNotTerminal(String batchId, String status) {
        SubagentBatchRecord latest = repository.findBatch(batchId).orElse(null);
        if (latest == null || "cancelled".equals(latest.status())) {
            return;
        }
        List<SubagentBatchItemRecord> items = repository.listItems(batchId);
        repository.updateBatchStatus(
                batchId, status, buildSummaryText(items, status), latest.artifactsJson(), latest.acceptanceJson());
    }

    private SubagentBatchRecord requireOwnedBatch(String userId, String threadId, String batchId) {
        requireNonBlank(userId, "userId");
        requireNonBlank(threadId, "threadId");
        requireNonBlank(batchId, "batchId");
        SubagentBatchRecord batch = repository
                .findBatchByIdAndUser(batchId.trim(), userId.trim())
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Subagent batch not found: " + batchId));
        if (!Objects.equals(threadId.trim(), batch.threadId())) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Subagent batch not found: " + batchId);
        }
        return batch;
    }

    private BatchControl controlFor(String batchId) {
        return controls.computeIfAbsent(batchId, ignored -> new BatchControl());
    }

    private static Map<String, String> collectDependencyOutputs(
            SubagentBatchItemRecord item, Map<String, SubagentBatchItemRecord> byKey) {
        List<String> deps = parseDependsOn(item.dependsOnJson());
        if (deps.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (String depKey : deps) {
            SubagentBatchItemRecord dep = byKey.get(depKey);
            if (dep != null
                    && dep.resultSummary() != null
                    && !dep.resultSummary().isBlank()) {
                out.put(depKey, dep.resultSummary());
            }
        }
        return Map.copyOf(out);
    }

    private static BatchView buildView(SubagentBatchRecord batch, List<SubagentBatchItemRecord> items) {
        List<SubagentBatchItemRecord> safeItems = items == null ? List.of() : List.copyOf(items);
        BatchStats stats = computeStats(safeItems);
        String title = extractTitle(batch.acceptanceJson(), safeItems.size());
        int maxConcurrency = extractMaxConcurrency(batch.acceptanceJson());
        return new BatchView(batch, title, maxConcurrency, stats, safeItems);
    }

    public static BatchStats computeStats(List<SubagentBatchItemRecord> items) {
        int total = items.size();
        int completed = 0;
        int failed = 0;
        int running = 0;
        int pending = 0;
        int cancelled = 0;
        for (SubagentBatchItemRecord item : items) {
            String status = item.status() == null ? "pending" : item.status();
            switch (status) {
                case "completed" -> completed++;
                case "failed" -> failed++;
                case "running" -> running++;
                case "cancelled" -> cancelled++;
                default -> pending++;
            }
        }
        return new BatchStats(total, completed, failed, running, pending, cancelled);
    }

    private static String buildSummaryText(List<SubagentBatchItemRecord> items, String status) {
        BatchStats stats = computeStats(items);
        return switch (status) {
            case "completed" -> "Completed " + stats.completedItems() + "/" + stats.totalItems() + " items";
            case "paused" -> "Paused (" + stats.completedItems() + "/" + stats.totalItems() + " completed)";
            case "cancelled" -> "Cancelled (" + stats.completedItems() + "/" + stats.totalItems() + " completed)";
            case "partial_failed" -> "Completed " + stats.completedItems() + "/" + stats.totalItems() + " items ("
                    + stats.failedItems() + " failed)";
            case "failed" -> "Failed (" + stats.failedItems() + "/" + stats.totalItems() + " failed)";
            default -> "Running (" + stats.completedItems() + "/" + stats.totalItems() + " completed)";
        };
    }

    public static List<String> parseDependsOn(String dependsOnJson) {
        if (dependsOnJson == null || dependsOnJson.isBlank() || "[]".equals(dependsOnJson.trim())) {
            return List.of();
        }
        try {
            List<String> parsed = JsonUtils.mapper().readValue(dependsOnJson, new TypeReference<>() {});
            if (parsed == null || parsed.isEmpty()) {
                return List.of();
            }
            Set<String> clean = new LinkedHashSet<>();
            for (String s : parsed) {
                if (s != null && !s.isBlank()) {
                    clean.add(s.trim());
                }
            }
            return List.copyOf(clean);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static List<NormalizedItemSpec> validateAndNormalizeItems(List<CreateBatchItemSpec> rawItems) {
        List<NormalizedItemSpec> normalized = new ArrayList<>(rawItems.size());
        Set<String> seenKeys = new LinkedHashSet<>();
        for (int i = 0; i < rawItems.size(); i++) {
            CreateBatchItemSpec spec = rawItems.get(i);
            if (spec == null) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Batch item must not be null");
            }
            String prompt = spec.prompt() == null ? "" : spec.prompt().trim();
            if (prompt.isEmpty()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Batch item prompt must not be blank");
            }
            if (prompt.length() > MAX_PROMPT_CHARS) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Batch item prompt exceeds maximum length of " + MAX_PROMPT_CHARS);
            }
            String key = (spec.itemKey() == null || spec.itemKey().isBlank())
                    ? "task-" + (i + 1)
                    : spec.itemKey().trim();
            if (key.length() > 128) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "item_key exceeds 128 characters: " + key);
            }
            if (!seenKeys.add(key)) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Duplicate item_key in batch: " + key);
            }
            String role = (spec.roleName() == null || spec.roleName().isBlank())
                    ? DEFAULT_ROLE_NAME
                    : spec.roleName().trim();
            if (role.length() > 64) {
                role = role.substring(0, 64);
            }
            String modelName = (spec.modelName() == null || spec.modelName().isBlank())
                    ? null
                    : spec.modelName().trim();
            Set<String> deps = new LinkedHashSet<>();
            if (spec.dependsOn() != null) {
                for (String dep : spec.dependsOn()) {
                    if (dep != null && !dep.isBlank()) {
                        deps.add(dep.trim());
                    }
                }
            }
            normalized.add(new NormalizedItemSpec(key, role, modelName, prompt, List.copyOf(deps)));
        }
        return normalized;
    }

    private static void validateDagAcyclic(List<NormalizedItemSpec> items) {
        Map<String, List<String>> depsByKey = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();

        for (NormalizedItemSpec item : items) {
            depsByKey.put(item.itemKey(), item.dependsOn());
            inDegree.put(item.itemKey(), 0);
            dependents.put(item.itemKey(), new ArrayList<>());
        }

        for (NormalizedItemSpec item : items) {
            for (String dep : item.dependsOn()) {
                if (!depsByKey.containsKey(dep)) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT,
                            "Item '" + item.itemKey() + "' depends on unknown item_key: " + dep);
                }
                if (Objects.equals(dep, item.itemKey())) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT, "Item '" + item.itemKey() + "' cannot depend on itself");
                }
                dependents.get(dep).add(item.itemKey());
                inDegree.put(item.itemKey(), inDegree.get(item.itemKey()) + 1);
            }
        }

        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.add(entry.getKey());
            }
        }
        int visited = 0;
        while (!queue.isEmpty()) {
            String cur = queue.removeFirst();
            visited++;
            for (String next : dependents.get(cur)) {
                int remaining = inDegree.get(next) - 1;
                inDegree.put(next, remaining);
                if (remaining == 0) {
                    queue.addLast(next);
                }
            }
        }
        if (visited != items.size()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Subagent batch depends_on contains a cycle");
        }
    }

    private static String normalizeTitle(String rawTitle, int itemCount) {
        if (rawTitle == null || rawTitle.isBlank()) {
            return "批量子任务研究 (" + itemCount + " 项)";
        }
        String trimmed = rawTitle.trim();
        return trimmed.length() > MAX_TITLE_CHARS ? trimmed.substring(0, MAX_TITLE_CHARS) : trimmed;
    }

    private static int clampConcurrency(Integer requested) {
        if (requested == null || requested <= 0) {
            return DEFAULT_MAX_CONCURRENCY;
        }
        return Math.max(1, Math.min(requested, MAX_ALLOWED_CONCURRENCY));
    }

    private static String extractTitle(String acceptanceJson, int fallbackCount) {
        Map<String, Object> meta = parseAcceptanceMeta(acceptanceJson);
        Object raw = meta.get("title");
        if (raw != null && !String.valueOf(raw).isBlank()) {
            return String.valueOf(raw).trim();
        }
        return "批量子任务研究 (" + fallbackCount + " 项)";
    }

    private static int extractMaxConcurrency(String acceptanceJson) {
        Map<String, Object> meta = parseAcceptanceMeta(acceptanceJson);
        Object raw = meta.get("max_concurrency");
        if (raw instanceof Number n) {
            return clampConcurrency(n.intValue());
        }
        return DEFAULT_MAX_CONCURRENCY;
    }

    private static Map<String, Object> parseAcceptanceMeta(String acceptanceJson) {
        if (acceptanceJson == null || acceptanceJson.isBlank() || "{}".equals(acceptanceJson.trim())) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.mapper().readValue(acceptanceJson, new TypeReference<>() {});
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, fieldName + " must not be blank");
        }
    }

    private static SubagentItemExecutor defaultSubagentExecutor(
            DigitalEmployeeAgentFactory agentFactory,
            WakerLlmModelFactory modelFactory,
            String defaultEmployeeId,
            String defaultModel) {
        String fallbackEmployee = (defaultEmployeeId == null || defaultEmployeeId.isBlank())
                ? DEFAULT_ROLE_NAME
                : defaultEmployeeId.trim();
        return (batch, item, dependencyOutputs) ->
                LlmPriorityContext.withPriority(PriorityLlmLimiter.Priority.BACKGROUND, () -> {
                    String effectivePrompt = composeItemPrompt(item, dependencyOutputs);
                    if (agentFactory != null) {
                        HarnessAgent agent = resolveAgentOrFallback(agentFactory, item.roleName(), fallbackEmployee);
                        if (agent != null) {
                            String subSessionId = "subagent:" + batch.id() + ":" + item.itemKey();
                            RuntimeContext.Builder ctxBuilder = RuntimeContext.builder()
                                    .sessionId(subSessionId)
                                    .userId(batch.userId());
                            if (item.modelName() != null && !item.modelName().isBlank()) {
                                ctxBuilder.put(
                                        WakerSessionContextHook.CTX_KEY_MODEL_NAME,
                                        item.modelName().trim());
                            }
                            Msg reply = agent.call(effectivePrompt, ctxBuilder.build())
                                    .contextWrite(
                                            LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.BACKGROUND))
                                    .block();
                            String content =
                                    reply == null || reply.getTextContent() == null ? "" : reply.getTextContent();
                            return new ItemExecutionOutput(content, List.of(), Map.of());
                        }
                    }

                    if (modelFactory != null) {
                        String effectiveModel =
                                (item.modelName() != null && !item.modelName().isBlank())
                                        ? item.modelName().trim()
                                        : defaultModel;
                        Model model = modelFactory.createModel(effectiveModel);
                        List<Msg> messages = List.of(
                                Msg.builder()
                                        .role(MsgRole.SYSTEM)
                                        .textContent("You are a specialized subagent (role="
                                                + item.roleName()
                                                + ") executing an item in a parallel research batch. "
                                                + "Deliver a structured, concise Markdown research report.")
                                        .build(),
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .textContent(effectivePrompt)
                                        .build());
                        GenerateOptions options = GenerateOptions.builder()
                                .temperature(0.2)
                                .maxTokens(2048)
                                .build();
                        List<ChatResponse> chunks = model.stream(messages, List.of(), options)
                                .contextWrite(LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.BACKGROUND))
                                .collectList()
                                .block();
                        return new ItemExecutionOutput(collectResponseText(chunks), List.of(), Map.of());
                    }

                    throw new WakerException(
                            ErrorCode.SERVICE_UNAVAILABLE,
                            "No DigitalEmployeeAgentFactory or WakerLlmModelFactory available for subagent batch");
                });
    }

    private static HarnessAgent resolveAgentOrFallback(
            DigitalEmployeeAgentFactory agentFactory, String roleName, String fallbackEmployee) {
        if (roleName != null && !roleName.isBlank()) {
            try {
                return agentFactory.getOrCreateAgent(roleName.trim());
            } catch (WakerException ex) {
                if (!"EMPLOYEE_NOT_FOUND".equals(ex.code()) && !"EMPLOYEE_DISABLED".equals(ex.code())) {
                    throw ex;
                }
            }
        }
        try {
            return agentFactory.getOrCreateAgent(fallbackEmployee);
        } catch (WakerException ex) {
            if (!"EMPLOYEE_NOT_FOUND".equals(ex.code()) && !"EMPLOYEE_DISABLED".equals(ex.code())) {
                throw ex;
            }
            return null;
        }
    }

    private static String composeItemPrompt(SubagentBatchItemRecord item, Map<String, String> dependencyOutputs) {
        if (dependencyOutputs == null || dependencyOutputs.isEmpty()) {
            return item.prompt();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<dependency_outputs>\n");
        for (Map.Entry<String, String> entry : dependencyOutputs.entrySet()) {
            sb.append("### [").append(entry.getKey()).append("]\n");
            sb.append(entry.getValue()).append("\n\n");
        }
        sb.append("</dependency_outputs>\n\n");
        sb.append(item.prompt());
        return sb.toString();
    }

    private static String collectResponseText(List<ChatResponse> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ChatResponse chunk : chunks) {
            if (chunk == null || chunk.getContent() == null) {
                continue;
            }
            for (ContentBlock block : chunk.getContent()) {
                if (block instanceof TextBlock tb && tb.getText() != null) {
                    sb.append(tb.getText());
                }
            }
        }
        return sb.toString();
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        for (BatchControl control : controls.values()) {
            control.cancelled.set(true);
            for (CompletableFuture<Void> future : control.activeFutures) {
                future.cancel(true);
            }
        }
        virtualExecutor.shutdownNow();
    }

    private record NormalizedItemSpec(
            String itemKey, String roleName, String modelName, String prompt, List<String> dependsOn) {}
}
