package com.waker.runtime.signal;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.scheduler.CronScheduleHelper;
import com.waker.storage.signal.SignalEventRecord;
import com.waker.storage.signal.SignalEventRepository;
import com.waker.storage.signal.SignalSourceRecord;
import com.waker.storage.signal.SignalSourceRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Signal ingestion pipeline orchestrator:
 * fetches external feeds/webhooks, computes SHA-256 content hashes for zero-token deduplication via
 * {@link SignalEventRepository#insertIfAbsent}, and forwards novel signals to {@link RelevanceGate}.
 */
public class SignalWatcher {

    private static final Logger log = LoggerFactory.getLogger(SignalWatcher.class);

    private static final Set<String> RETRYABLE_GATE_DECISIONS =
            Set.of("pending", "error", "deferred", "budget_exceeded");

    private final SignalSourceRepository sourceRepository;
    private final SignalEventRepository eventRepository;
    private final SignalFetcher signalFetcher;
    private final RelevanceGate relevanceGate;
    private final Clock clock;
    private final ReentrantLock pollAllLock = new ReentrantLock();

    public SignalWatcher(
            SignalSourceRepository sourceRepository,
            SignalEventRepository eventRepository,
            SignalFetcher signalFetcher,
            RelevanceGate relevanceGate) {
        this(sourceRepository, eventRepository, signalFetcher, relevanceGate, Clock.systemUTC());
    }

    public SignalWatcher(
            SignalSourceRepository sourceRepository,
            SignalEventRepository eventRepository,
            SignalFetcher signalFetcher,
            RelevanceGate relevanceGate,
            Clock clock) {
        this.sourceRepository = Objects.requireNonNull(sourceRepository, "sourceRepository must not be null");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository must not be null");
        this.signalFetcher = Objects.requireNonNull(signalFetcher, "signalFetcher must not be null");
        this.relevanceGate = Objects.requireNonNull(relevanceGate, "relevanceGate must not be null");
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Manually polls a single signal source by ID, bypassing cron cadence checks.
     */
    public SignalIngestionResult pollSource(String sourceId) {
        SignalSourceRecord source = sourceRepository
                .findById(sourceId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Signal source not found: " + sourceId));
        if (!source.enabled()) {
            return new SignalIngestionResult(source.id(), 0, 0, 0, 0, 0, 0, List.of());
        }
        return executePollForSource(source);
    }

    /**
     * Polls all enabled pull-based sources whose cron cadence (if configured) is due, isolating
     * per-source failures so one broken feed never blocks others.
     */
    public List<SignalIngestionResult> pollAllEnabled() {
        if (!pollAllLock.tryLock()) {
            log.debug("Skipping pollAllEnabled because previous cycle is still active");
            return List.of();
        }
        try {
            Instant now = clock.instant();
            List<SignalSourceRecord> enabled = sourceRepository.listEnabled();
            List<SignalIngestionResult> results = new ArrayList<>();
            for (SignalSourceRecord source : enabled) {
                if ("webhook".equalsIgnoreCase(source.sourceType())) {
                    continue;
                }
                if (!isDueForCronPoll(source, now)) {
                    continue;
                }
                TraceContext trace = TraceContext.current().withUserId(source.userId());
                if (trace.traceId() == null || trace.traceId().isBlank()) {
                    trace = trace.withTraceId(TraceContext.generateTraceId());
                }
                try (TraceContext.Scope ignored = trace.openScope()) {
                    results.add(executePollForSource(source));
                } catch (Exception ex) {
                    log.warn("Signal poll failed for sourceId={}: {}", source.id(), ex.getMessage());
                }
            }
            return List.copyOf(results);
        } finally {
            pollAllLock.unlock();
        }
    }

    /**
     * Validates an inbound webhook signature (when configured) and routes the parsed event through
     * zero-token deduplication and relevance gating.
     */
    public SignalIngestionResult ingestWebhook(SignalSourceRecord source, byte[] rawBody, String signatureHeader) {
        Objects.requireNonNull(source, "source must not be null");
        if (!"webhook".equalsIgnoreCase(source.sourceType())) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Signal source is not of type webhook: " + source.id());
        }
        if (!source.enabled()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Webhook signal source is disabled: " + source.id());
        }
        String secret = WebhookSignatureVerifier.extractSecretFromConfig(source.configJson());
        WebhookSignatureVerifier.verifyOrThrow(secret, rawBody, signatureHeader);

        SignalItem item = SafeHttpSignalFetcher.parseWebhookPayload(rawBody, source);
        SignalIngestionResult result = ingestItems(source, List.of(item));
        boolean hasTransientUnfinished =
                result.budgetExceededCount() > 0 || hasRetryableEvent(source.id(), item.computeContentHash());
        String nextFp = hasTransientUnfinished ? source.lastFingerprint() : item.computeContentHash();
        sourceRepository.updatePollState(source.id(), clock.instant(), nextFp);
        return result;
    }

    /**
     * Deduplicates normalized {@link SignalItem}s against {@link SignalEventRepository} with zero LLM
     * tokens spent on duplicates, forwarding only novel signals to {@link RelevanceGate}.
     */
    public SignalIngestionResult ingestItems(SignalSourceRecord source, List<SignalItem> items) {
        Objects.requireNonNull(source, "source must not be null");
        if (items == null || items.isEmpty()) {
            return new SignalIngestionResult(source.id(), 0, 0, 0, 0, 0, 0, List.of());
        }

        int fetchedCount = items.size();
        int newCount = 0;
        int deduplicatedCount = 0;
        int triggeredCount = 0;
        int skippedCount = 0;
        int budgetExceededCount = 0;
        List<String> digestIds = new ArrayList<>();
        String employeeId = (source.employeeId() == null || source.employeeId().isBlank())
                ? "general-assistant"
                : source.employeeId();

        for (SignalItem item : items) {
            if (item == null) {
                continue;
            }
            String contentHash = item.computeContentHash();
            Instant now = clock.instant();
            String payloadJson = buildEventPayloadJson(source, item);
            SignalEventRecord event = new SignalEventRecord(
                    UUID.randomUUID().toString(),
                    source.id(),
                    contentHash,
                    truncate(item.title(), 512),
                    item.url(),
                    payloadJson,
                    null,
                    "pending",
                    "",
                    null,
                    employeeId,
                    null,
                    now);

            boolean inserted = eventRepository.insertIfAbsent(event);
            SignalEventRecord eventToEvaluate = event;
            if (!inserted) {
                Optional<SignalEventRecord> existingOpt = eventRepository.findBySourceAndHash(source.id(), contentHash);
                if (existingOpt.isPresent()
                        && isRetryableDecision(existingOpt.get().gateDecision())) {
                    eventToEvaluate = existingOpt.get();
                } else {
                    // Zero-token deduplication: already evaluated terminal signal is dropped without calling LLM
                    deduplicatedCount++;
                    continue;
                }
            } else {
                newCount++;
            }
            RelevanceGateResult gateResult = relevanceGate.evaluateAndAct(source, eventToEvaluate);
            if (gateResult.budgetExceeded()) {
                budgetExceededCount++;
            } else if ("trigger".equalsIgnoreCase(gateResult.decision())) {
                triggeredCount++;
                if (gateResult.digestId() != null) {
                    digestIds.add(gateResult.digestId());
                }
            } else {
                skippedCount++;
            }
        }

        return new SignalIngestionResult(
                source.id(),
                fetchedCount,
                newCount,
                deduplicatedCount,
                triggeredCount,
                skippedCount,
                budgetExceededCount,
                List.copyOf(digestIds));
    }

    private SignalIngestionResult executePollForSource(SignalSourceRecord source) {
        String type =
                source.sourceType() == null ? "" : source.sourceType().trim().toLowerCase(Locale.ROOT);
        if ("webhook".equals(type)) {
            return new SignalIngestionResult(source.id(), 0, 0, 0, 0, 0, 0, List.of());
        }
        SignalFetchResult fetchResult = signalFetcher.fetch(source);
        List<SignalItem> items = fetchResult.items() == null ? List.of() : fetchResult.items();
        SignalIngestionResult result = ingestItems(source, items);
        Instant now = clock.instant();
        boolean hasTransientFailure = items.stream()
                .filter(Objects::nonNull)
                .anyMatch(it -> hasRetryableEvent(source.id(), it.computeContentHash()));
        String nextFingerprint = (!hasTransientFailure && fetchResult.nextFingerprint() != null)
                ? fetchResult.nextFingerprint()
                : source.lastFingerprint();
        sourceRepository.updatePollState(source.id(), now, nextFingerprint);
        return result;
    }

    private boolean hasRetryableEvent(String sourceId, String contentHash) {
        return eventRepository
                .findBySourceAndHash(sourceId, contentHash)
                .map(ev -> isRetryableDecision(ev.gateDecision()))
                .orElse(false);
    }

    private static boolean isRetryableDecision(String decision) {
        if (decision == null || decision.isBlank()) {
            return true;
        }
        return RETRYABLE_GATE_DECISIONS.contains(decision.trim().toLowerCase(Locale.ROOT));
    }

    private static boolean isDueForCronPoll(SignalSourceRecord source, Instant now) {
        if (source.cronExpr() == null || source.cronExpr().isBlank() || source.lastPolledAt() == null) {
            return true;
        }
        try {
            Instant nextDue = CronScheduleHelper.nextTrigger(source.cronExpr(), "UTC", source.lastPolledAt());
            return nextDue == null || !nextDue.isAfter(now);
        } catch (Exception ex) {
            log.warn(
                    "Invalid cron_expr '{}' on signal sourceId={}: {}",
                    source.cronExpr(),
                    source.id(),
                    ex.getMessage());
            return false;
        }
    }

    private static String buildEventPayloadJson(SignalSourceRecord source, SignalItem item) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("source_type", source.sourceType());
        map.put("title", item.title());
        if (item.url() != null) {
            map.put("url", item.url());
        }
        if (item.externalId() != null) {
            map.put("external_id", item.externalId());
        }
        if (item.publishedAt() != null) {
            map.put("published_at", item.publishedAt().toString());
        }
        map.put("content", item.content());
        if (!item.metadata().isEmpty()) {
            map.put("metadata", item.metadata());
        }
        return JsonUtils.toJson(map);
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
