package com.waker.server.signal;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.runtime.scheduler.CronScheduleHelper;
import com.waker.runtime.signal.RelevanceGate;
import com.waker.runtime.signal.RelevanceGateResult;
import com.waker.runtime.signal.SignalIngestionResult;
import com.waker.runtime.signal.SignalItem;
import com.waker.runtime.signal.SignalWatcher;
import com.waker.runtime.signal.WebhookSignatureVerifier;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.server.channel.policy.ProactiveImDispatcher;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.scheduler.NotificationOutboxRecord;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.signal.ProactiveDigestRecord;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.signal.SignalEventRecord;
import com.waker.storage.signal.SignalEventRepository;
import com.waker.storage.signal.SignalSourceRecord;
import com.waker.storage.signal.SignalSourceRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for proactive signal sources, manual polling, signed webhook ingestion,
 * test signal triggering, manual digest generation/summarization, outbox inspection/retry,
 * and employee-authored proactive digests.
 */
@RestController
@RequestMapping("/api")
public final class SignalController {

    private static final Set<String> SUPPORTED_SOURCE_TYPES = Set.of("rss", "git", "web_diff", "webhook");
    private static final Set<String> SENSITIVE_CONFIG_KEYS =
            Set.of("secret", "client_secret", "app_secret", "bot_token", "session_webhook", "context_token");
    private static final String BUILTIN_TEST_SOURCE_NAME = "内置测试信号源";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final SignalSourceRepository sourceRepository;
    private final SignalEventRepository eventRepository;
    private final ProactiveDigestRepository digestRepository;
    private final SignalWatcher signalWatcher;
    private final UrlSafetyValidator urlSafetyValidator;
    private final ProjectRepository projectRepository;
    private final NotificationOutboxRepository outboxRepository;
    private final ProactiveImDispatcher proactiveImDispatcher;
    private final RelevanceGate relevanceGate;

    public SignalController(
            SignalSourceRepository sourceRepository,
            SignalEventRepository eventRepository,
            ProactiveDigestRepository digestRepository,
            SignalWatcher signalWatcher,
            UrlSafetyValidator urlSafetyValidator,
            ObjectProvider<ProjectRepository> projectRepositoryProvider) {
        this.sourceRepository = Objects.requireNonNull(sourceRepository, "sourceRepository must not be null");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository must not be null");
        this.digestRepository = Objects.requireNonNull(digestRepository, "digestRepository must not be null");
        this.signalWatcher = Objects.requireNonNull(signalWatcher, "signalWatcher must not be null");
        this.urlSafetyValidator = Objects.requireNonNull(urlSafetyValidator, "urlSafetyValidator must not be null");
        this.projectRepository = projectRepositoryProvider == null ? null : projectRepositoryProvider.getIfAvailable();
        this.outboxRepository = null;
        this.proactiveImDispatcher = null;
        this.relevanceGate = null;
    }

    @Autowired
    public SignalController(
            SignalSourceRepository sourceRepository,
            SignalEventRepository eventRepository,
            ProactiveDigestRepository digestRepository,
            SignalWatcher signalWatcher,
            UrlSafetyValidator urlSafetyValidator,
            ObjectProvider<ProjectRepository> projectRepositoryProvider,
            ObjectProvider<NotificationOutboxRepository> outboxRepositoryProvider,
            ObjectProvider<ProactiveImDispatcher> proactiveImDispatcherProvider,
            ObjectProvider<RelevanceGate> relevanceGateProvider) {
        this.sourceRepository = Objects.requireNonNull(sourceRepository, "sourceRepository must not be null");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository must not be null");
        this.digestRepository = Objects.requireNonNull(digestRepository, "digestRepository must not be null");
        this.signalWatcher = Objects.requireNonNull(signalWatcher, "signalWatcher must not be null");
        this.urlSafetyValidator = Objects.requireNonNull(urlSafetyValidator, "urlSafetyValidator must not be null");
        this.projectRepository = projectRepositoryProvider == null ? null : projectRepositoryProvider.getIfAvailable();
        this.outboxRepository = outboxRepositoryProvider == null ? null : outboxRepositoryProvider.getIfAvailable();
        this.proactiveImDispatcher =
                proactiveImDispatcherProvider == null ? null : proactiveImDispatcherProvider.getIfAvailable();
        this.relevanceGate = relevanceGateProvider == null ? null : relevanceGateProvider.getIfAvailable();
    }

    @GetMapping("/signals/sources")
    public List<SignalSourceResponse> listSources(
            @RequestParam(name = "project_id", required = false) String projectId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        double defaultThreshold = resolveDefaultThreshold();
        if (projectId != null && !projectId.isBlank()) {
            verifyProjectOwnership(projectId, user.userId());
            return sourceRepository.listByProject(projectId.trim(), user.userId()).stream()
                    .map(r -> SignalSourceResponse.from(r, defaultThreshold))
                    .toList();
        }
        return listAllUserSources(user.userId()).stream()
                .map(r -> SignalSourceResponse.from(r, defaultThreshold))
                .toList();
    }

    @PostMapping("/signals/sources")
    public SignalSourceResponse createSource(@RequestBody CreateSignalSourceRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        Objects.requireNonNull(request, "request must not be null");
        if (request.name() == null || request.name().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Signal source name must not be blank");
        }
        if (request.projectId() == null || request.projectId().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "project_id must not be blank");
        }
        String projectId = request.projectId().trim();
        verifyProjectOwnership(projectId, user.userId());

        String sourceType =
                request.sourceType() == null ? "" : request.sourceType().trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_SOURCE_TYPES.contains(sourceType)) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unsupported source_type: " + request.sourceType());
        }

        String id = UUID.randomUUID().toString();
        String endpointUrl = validateEndpointUrl(sourceType, request.endpointUrl(), id);
        String normalizedCron = normalizeAndValidateCron(request.cronExpr());
        String employeeId =
                (request.employeeId() == null || request.employeeId().isBlank())
                        ? "general-assistant"
                        : request.employeeId().trim();
        String configJson = mergeSourceConfig(
                Map.of(),
                request.config(),
                request.relevanceThreshold(),
                request.deliveryChannel(),
                request.deliveryTarget());
        boolean enabled = request.enabled() == null || request.enabled();

        Instant now = Instant.now();
        SignalSourceRecord record = new SignalSourceRecord(
                id,
                user.userId(),
                projectId,
                employeeId,
                request.name().trim(),
                sourceType,
                endpointUrl,
                configJson,
                normalizedCron,
                enabled,
                null,
                null,
                now,
                now);
        sourceRepository.create(record);
        return SignalSourceResponse.from(record, resolveDefaultThreshold());
    }

    @PatchMapping("/signals/sources/{sourceId}")
    public SignalSourceResponse updateSource(
            @PathVariable("sourceId") String sourceId, @RequestBody UpdateSignalSourceRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        SignalSourceRecord existing = requireOwnedSource(sourceId, user.userId());

        String name = (request.name() == null || request.name().isBlank())
                ? existing.name()
                : request.name().trim();
        String endpointUrl =
                (request.endpointUrl() == null || request.endpointUrl().isBlank())
                        ? existing.endpointUrl()
                        : validateEndpointUrl(existing.sourceType(), request.endpointUrl(), existing.id());
        String configJson = mergeSourceConfig(
                parsePayloadMap(existing.configJson()),
                request.config(),
                request.relevanceThreshold(),
                request.deliveryChannel(),
                request.deliveryTarget());
        String cronExpr =
                request.cronExpr() == null ? existing.cronExpr() : normalizeAndValidateCron(request.cronExpr());
        String employeeId =
                (request.employeeId() == null || request.employeeId().isBlank())
                        ? existing.employeeId()
                        : request.employeeId().trim();
        boolean enabled = request.enabled() == null ? existing.enabled() : request.enabled();

        sourceRepository.update(
                existing.id(), user.userId(), name, endpointUrl, configJson, cronExpr, employeeId, enabled);
        return SignalSourceResponse.from(requireOwnedSource(existing.id(), user.userId()), resolveDefaultThreshold());
    }

    @DeleteMapping("/signals/sources/{sourceId}")
    public Map<String, Object> deleteSource(@PathVariable("sourceId") String sourceId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        requireOwnedSource(sourceId, user.userId());
        sourceRepository.deleteByIdAndUser(sourceId, user.userId());
        return Map.of("status", "deleted", "source_id", sourceId);
    }

    @PostMapping("/signals/sources/{sourceId}/poll")
    public SignalIngestionResponse pollSource(@PathVariable("sourceId") String sourceId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        requireOwnedSource(sourceId, user.userId());
        return SignalIngestionResponse.from(signalWatcher.pollSource(sourceId));
    }

    @PostMapping("/signals/webhook/{sourceId}")
    public SignalIngestionResponse receiveWebhook(
            @PathVariable("sourceId") String sourceId,
            @RequestBody(required = false) byte[] rawBody,
            @RequestHeader(name = WebhookSignatureVerifier.SIGNATURE_HEADER, required = false) String signature) {
        SignalSourceRecord source = sourceRepository
                .findById(sourceId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Signal source not found: " + sourceId));
        AuthenticatedUser caller = AuthContext.current();
        String secret = WebhookSignatureVerifier.extractSecretFromConfig(source.configJson());
        if (caller == null) {
            if (secret == null || secret.isBlank()) {
                throw new WakerException(
                        ErrorCode.UNAUTHORIZED,
                        "Anonymous webhook ingress requires a configured HMAC secret on the signal source");
            }
        } else if (!caller.userId().equals(source.userId())) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Signal source does not belong to authenticated user");
        }
        return SignalIngestionResponse.from(
                signalWatcher.ingestWebhook(source, rawBody == null ? new byte[0] : rawBody, signature));
    }

    @GetMapping("/signals/events")
    public List<SignalEventResponse> listEvents(
            @RequestParam(name = "source_id", required = false) String sourceId,
            @RequestParam(name = "decision", required = false) String decision,
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        double defaultThreshold = resolveDefaultThreshold();
        DigestLookup digestLookup = buildDigestLookup(user.userId());

        if (sourceId != null && !sourceId.isBlank()) {
            SignalSourceRecord ownedSource = requireOwnedSource(sourceId.trim(), user.userId());
            return eventRepository.listBySource(ownedSource.id(), safeLimit, safeOffset).stream()
                    .filter(ev ->
                            decision == null || decision.isBlank() || decision.equalsIgnoreCase(ev.gateDecision()))
                    .map(ev -> toEventResponse(ev, ownedSource, defaultThreshold, digestLookup))
                    .toList();
        }

        Map<String, SignalSourceRecord> sourceById = listAllUserSourcesMap(user.userId());
        if (sourceById.isEmpty()) {
            return List.of();
        }

        if (decision != null && !decision.isBlank()) {
            return eventRepository.listByGateDecision(decision.trim(), safeLimit).stream()
                    .filter(ev -> sourceById.containsKey(ev.sourceId()))
                    .map(ev -> toEventResponse(ev, sourceById.get(ev.sourceId()), defaultThreshold, digestLookup))
                    .toList();
        }

        List<SignalEventRecord> aggregated = new ArrayList<>();
        for (String ownedId : sourceById.keySet()) {
            aggregated.addAll(eventRepository.listBySource(ownedId, safeLimit, 0));
        }
        return aggregated.stream()
                .sorted(Comparator.comparing(
                                SignalEventRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .map(ev -> toEventResponse(ev, sourceById.get(ev.sourceId()), defaultThreshold, digestLookup))
                .toList();
    }

    @PostMapping("/signals/test")
    public GenerateDigestActionResponse testSignal(@RequestBody(required = false) TestSignalRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        RelevanceGate gate = requireRelevanceGate();
        TestSignalRequest req = request == null
                ? new TestSignalRequest(null, null, null, null, null, null, null, null, null, null)
                : request;

        SignalSourceRecord source = resolveTestSignalSource(user.userId(), req.projectId(), req.sourceId());
        String employeeIdOverride = cleanBlank(req.employeeId());
        String deliveryChannelOverride = cleanBlank(req.deliveryChannel());
        String deliveryTargetOverride = cleanBlank(req.deliveryTarget());
        boolean bypassThreshold = req.bypassThreshold() == null || req.bypassThreshold();
        boolean dispatchNow = req.dispatchNow() == null || req.dispatchNow();

        String nonce = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        String title = firstNonBlank(req.title(), "【测试信号】主动感知链路验证 " + nonce.substring(0, 8));
        String content = firstNonBlank(req.content(), "这是一条用于端到端验证主动感知、简报生成与 IM 投递回执的测试信号。");
        String url = cleanBlank(req.url());
        if (url != null) {
            url = urlSafetyValidator.validatePublicHttpUrl(url).toString();
        }
        Map<String, Object> payloadMap = new LinkedHashMap<>();
        payloadMap.put("content", content);
        payloadMap.put("nonce", nonce);
        payloadMap.put("source", "manual_test");
        String contentHash = SignalItem.sha256Hex(title + "\n" + nonce + "\n" + content);
        Instant now = Instant.now();

        SignalEventRecord event = new SignalEventRecord(
                eventId,
                source.id(),
                contentHash,
                title,
                url,
                JsonUtils.toJson(payloadMap),
                null,
                "pending",
                "",
                null,
                firstNonBlank(employeeIdOverride, source.employeeId()),
                null,
                now);
        eventRepository.insertIfAbsent(event);

        RelevanceGateResult gateResult = bypassThreshold
                ? gate.forceGenerateDigest(
                        source, event, employeeIdOverride, deliveryChannelOverride, deliveryTargetOverride)
                : gate.evaluateAndAct(source, event);

        return finalizeDigestAction(
                user.userId(),
                eventId,
                List.of(eventId),
                gateResult,
                source,
                deliveryChannelOverride,
                deliveryTargetOverride,
                dispatchNow,
                !bypassThreshold && (deliveryChannelOverride != null || deliveryTargetOverride != null));
    }

    @PostMapping("/signals/events/{eventId}/generate-digest")
    public GenerateDigestActionResponse generateDigestFromEvent(
            @PathVariable("eventId") String eventId, @RequestBody(required = false) GenerateDigestRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        RelevanceGate gate = requireRelevanceGate();
        SignalEventRecord event = eventRepository
                .findById(eventId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Signal event not found: " + eventId));
        SignalSourceRecord source = sourceRepository
                .findById(event.sourceId())
                .orElseThrow(
                        () -> new WakerException(ErrorCode.NOT_FOUND, "Signal source not found: " + event.sourceId()));
        if (!user.isAdmin() && !user.userId().equals(source.userId())) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Signal event does not belong to authenticated user");
        }

        String employeeIdOverride = request == null ? null : cleanBlank(request.employeeId());
        String deliveryChannelOverride = request == null ? null : cleanBlank(request.deliveryChannel());
        String deliveryTargetOverride = request == null ? null : cleanBlank(request.deliveryTarget());
        boolean dispatchNow = request == null || request.dispatchNow() == null || request.dispatchNow();

        RelevanceGateResult gateResult = gate.forceGenerateDigest(
                source, event, employeeIdOverride, deliveryChannelOverride, deliveryTargetOverride);

        return finalizeDigestAction(
                source.userId(),
                event.id(),
                List.of(event.id()),
                gateResult,
                source,
                deliveryChannelOverride,
                deliveryTargetOverride,
                dispatchNow,
                false);
    }

    @PostMapping("/signals/events/summarize")
    public GenerateDigestActionResponse summarizeEvents(@RequestBody(required = false) SummarizeEventsRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        RelevanceGate gate = requireRelevanceGate();
        SummarizeEventsRequest req =
                request == null ? new SummarizeEventsRequest(null, null, null, null, null, null, null) : request;

        Map<String, SignalSourceRecord> sourceById = listAllUserSourcesMap(user.userId());
        List<SignalEventRecord> selectedEvents = new ArrayList<>();
        if (req.eventIds() != null && !req.eventIds().isEmpty()) {
            Set<String> seenIds = new LinkedHashSet<>();
            for (String rawId : req.eventIds()) {
                if (rawId == null || rawId.isBlank() || !seenIds.add(rawId.trim())) {
                    continue;
                }
                String eid = rawId.trim();
                SignalEventRecord ev = eventRepository
                        .findById(eid)
                        .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Signal event not found: " + eid));
                SignalSourceRecord src = sourceById.get(ev.sourceId());
                if (src == null) {
                    if (user.isAdmin()) {
                        src = sourceRepository
                                .findById(ev.sourceId())
                                .orElseThrow(() -> new WakerException(
                                        ErrorCode.NOT_FOUND, "Signal source not found: " + ev.sourceId()));
                        sourceById.put(src.id(), src);
                    } else {
                        throw new WakerException(
                                ErrorCode.FORBIDDEN, "Signal event does not belong to authenticated user: " + eid);
                    }
                }
                selectedEvents.add(ev);
            }
        } else {
            selectedEvents = eventRepository.listByGateDecision("skip", 200).stream()
                    .filter(ev -> sourceById.containsKey(ev.sourceId()))
                    .sorted(Comparator.comparing(
                                    SignalEventRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                            .reversed())
                    .limit(20)
                    .toList();
        }

        if (selectedEvents.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "No signal events available to summarize");
        }

        SignalSourceRecord firstSource =
                sourceById.get(selectedEvents.getFirst().sourceId());
        String ownerUserId = firstSource != null ? firstSource.userId() : user.userId();
        String projectId = cleanBlank(req.projectId());
        if (projectId != null) {
            verifyProjectOwnership(projectId, ownerUserId);
        } else {
            projectId = firstSource != null ? firstSource.projectId() : null;
        }
        String employeeId = firstNonBlank(
                cleanBlank(req.employeeId()),
                firstNonBlank(
                        selectedEvents.getFirst().employeeId(), firstSource == null ? null : firstSource.employeeId()));
        String deliveryChannelOverride = cleanBlank(req.deliveryChannel());
        String deliveryTargetOverride = cleanBlank(req.deliveryTarget());
        boolean dispatchNow = req.dispatchNow() == null || req.dispatchNow();

        RelevanceGateResult gateResult = gate.summarizeEventsIntoDigest(
                ownerUserId,
                projectId,
                employeeId,
                cleanBlank(req.title()),
                sourceById,
                selectedEvents,
                deliveryChannelOverride,
                deliveryTargetOverride);

        List<String> mergedIds =
                selectedEvents.stream().map(SignalEventRecord::id).toList();
        return finalizeDigestAction(
                ownerUserId,
                selectedEvents.getFirst().id(),
                mergedIds,
                gateResult,
                firstSource,
                deliveryChannelOverride,
                deliveryTargetOverride,
                dispatchNow,
                false);
    }

    @GetMapping("/signals/outbox")
    public List<OutboxRecordResponse> listOutbox(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        NotificationOutboxRepository repo = requireOutboxRepository();
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return repo.listByUser(user.userId(), cleanBlank(status), safeLimit).stream()
                .map(OutboxRecordResponse::from)
                .toList();
    }

    @PostMapping("/signals/outbox/{outboxId}/retry")
    public OutboxRecordResponse retryOutbox(
            @PathVariable("outboxId") String outboxId, @RequestBody(required = false) JsonNode body) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        NotificationOutboxRepository repo = requireOutboxRepository();
        NotificationOutboxRecord existing = repo.findById(outboxId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Outbox record not found: " + outboxId));
        if (!user.isAdmin() && !user.userId().equals(existing.userId())) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Outbox record does not belong to authenticated user");
        }

        String nextChannel = existing.channelType();
        boolean dispatchNow = true;
        Map<String, Object> payload = parsePayloadMap(existing.payloadJson());

        if (body != null && body.isObject()) {
            if (body.hasNonNull("channel_type")) {
                String candidateChannel =
                        body.get("channel_type").asText("").trim().toLowerCase(Locale.ROOT);
                if (!candidateChannel.isEmpty()) {
                    nextChannel = candidateChannel;
                }
            }
            if (body.has("delivery_target")) {
                // Explicitly supplied delivery_target (even empty string "" or null) clears stale target fields first
                payload.remove("delivery_target");
                payload.remove("recipient");
                payload.remove("external_chat_id");
                payload.remove("external_user_id");
                String rawTarget = body.get("delivery_target").isNull()
                        ? ""
                        : body.get("delivery_target").asText("").trim();
                if (!rawTarget.isEmpty()) {
                    ProactiveImDispatcher.applyExplicitTargetToPayload(payload, nextChannel, rawTarget);
                }
            } else if (body.hasNonNull("channel_type")) {
                // Channel changed without overriding delivery_target: align recipient vs IM ID fields
                String existingTarget = stringObj(payload.get("delivery_target"));
                if (!existingTarget.isEmpty()) {
                    payload.remove("recipient");
                    payload.remove("external_chat_id");
                    payload.remove("external_user_id");
                    ProactiveImDispatcher.applyExplicitTargetToPayload(payload, nextChannel, existingTarget);
                }
            }

            if (body.has("external_chat_id")) {
                String rawChatId = body.get("external_chat_id").isNull()
                        ? ""
                        : body.get("external_chat_id").asText("").trim();
                if (rawChatId.isEmpty()) {
                    payload.remove("external_chat_id");
                } else {
                    if (!body.has("delivery_target")) {
                        payload.remove("delivery_target");
                        payload.remove("recipient");
                        payload.remove("external_user_id");
                    }
                    payload.put("external_chat_id", rawChatId);
                }
            }
            if (body.has("external_user_id")) {
                String rawUserId = body.get("external_user_id").isNull()
                        ? ""
                        : body.get("external_user_id").asText("").trim();
                if (rawUserId.isEmpty()) {
                    payload.remove("external_user_id");
                } else {
                    if (!body.has("delivery_target") && !body.has("external_chat_id")) {
                        payload.remove("delivery_target");
                        payload.remove("recipient");
                        payload.remove("external_chat_id");
                    }
                    payload.put("external_user_id", rawUserId);
                }
            }
            if (body.hasNonNull("dispatch_now")) {
                dispatchNow = body.get("dispatch_now").asBoolean(true);
            }
        }

        repo.resetForRetry(outboxId, nextChannel, JsonUtils.toJson(payload));
        if (dispatchNow && proactiveImDispatcher != null) {
            return OutboxRecordResponse.from(proactiveImDispatcher.dispatchOutboxById(outboxId));
        }
        return OutboxRecordResponse.from(repo.findById(outboxId).orElseThrow());
    }

    @PostMapping("/signals/digests/{digestId}/dispatch")
    public OutboxRecordResponse dispatchDigest(
            @PathVariable("digestId") String digestId, @RequestBody(required = false) DispatchDigestRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (proactiveImDispatcher == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Proactive IM dispatcher is unavailable");
        }
        ProactiveDigestRecord digest = (user.isAdmin()
                        ? digestRepository.findById(digestId)
                        : digestRepository.findByIdAndUser(digestId, user.userId()))
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Proactive digest not found: " + digestId));
        String channelType = request == null ? null : cleanBlank(request.channelType());
        String deliveryTarget = request == null ? null : cleanBlank(request.deliveryTarget());
        boolean dispatchNow = request == null || request.dispatchNow() == null || request.dispatchNow();

        NotificationOutboxRecord updated =
                proactiveImDispatcher.enqueueAndDispatchDigest(digest, channelType, deliveryTarget, dispatchNow);
        return OutboxRecordResponse.from(updated);
    }

    @GetMapping("/digests")
    public List<ProactiveDigestResponse> listDigests(
            @RequestParam(name = "project_id", required = false) String projectId,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        List<ProactiveDigestRecord> records = (projectId != null && !projectId.isBlank())
                ? digestRepository.listByProject(projectId.trim(), user.userId(), limit, offset)
                : digestRepository.listByUser(user.userId(), limit, offset);
        return records.stream().map(ProactiveDigestResponse::from).toList();
    }

    @GetMapping("/digests/{digestId}")
    public ProactiveDigestResponse getDigest(@PathVariable("digestId") String digestId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        ProactiveDigestRecord record = digestRepository
                .findByIdAndUser(digestId, user.userId())
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Proactive digest not found: " + digestId));
        return ProactiveDigestResponse.from(record);
    }

    @PostMapping("/digests/{digestId}/ack")
    public ProactiveDigestResponse acknowledgeDigest(@PathVariable("digestId") String digestId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        ProactiveDigestRecord existing = digestRepository
                .findByIdAndUser(digestId, user.userId())
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Proactive digest not found: " + digestId));
        Instant ackTime = existing.deliveredAt() != null ? existing.deliveredAt() : Instant.now();
        digestRepository.updateDeliveryStatus(digestId, "acknowledged", ackTime);
        ProactiveDigestRecord updated = digestRepository
                .findByIdAndUser(digestId, user.userId())
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Proactive digest not found: " + digestId));
        return ProactiveDigestResponse.from(updated);
    }

    private GenerateDigestActionResponse finalizeDigestAction(
            String ownerUserId,
            String primaryEventId,
            List<String> mergedEventIds,
            RelevanceGateResult gateResult,
            SignalSourceRecord source,
            String deliveryChannelOverride,
            String deliveryTargetOverride,
            boolean dispatchNow,
            boolean forceEnqueueOverride) {
        String digestId = gateResult.digestId();
        ProactiveDigestRecord digest = null;
        NotificationOutboxRecord outbox = null;

        String effectiveChannel = firstNonBlank(
                deliveryChannelOverride,
                source == null ? "web" : firstNonBlank(primaryDeliveryChannel(source.configJson()), "web"));
        String effectiveTarget = firstNonBlank(
                deliveryTargetOverride,
                source == null ? "" : nullToEmpty(RelevanceGate.extractDeliveryTarget(source.configJson())));

        if (digestId != null && !digestId.isBlank()) {
            digest = digestRepository.findById(digestId).orElse(null);
            if (digest != null
                    && digest.deliveryChannel() != null
                    && !digest.deliveryChannel().isBlank()) {
                effectiveChannel = firstNonBlank(deliveryChannelOverride, digest.deliveryChannel());
            }
            if (digest != null && forceEnqueueOverride && proactiveImDispatcher != null) {
                outbox = proactiveImDispatcher.enqueueAndDispatchDigest(
                        digest, effectiveChannel, effectiveTarget, dispatchNow);
            } else if (outboxRepository != null) {
                String outboxId = NotificationOutboxRepository.deterministicId("digest", digestId, effectiveChannel);
                Optional<NotificationOutboxRecord> outboxOpt = outboxRepository.findById(outboxId);
                if (outboxOpt.isEmpty() && digest != null) {
                    String fallbackId =
                            NotificationOutboxRepository.deterministicId("digest", digestId, digest.deliveryChannel());
                    outboxOpt = outboxRepository.findById(fallbackId);
                }
                if (outboxOpt.isPresent()) {
                    outbox = outboxOpt.get();
                    if (dispatchNow && proactiveImDispatcher != null) {
                        outbox = proactiveImDispatcher.dispatchOutboxById(outbox.id());
                    }
                }
            }
            if (digest != null) {
                digest = digestRepository.findById(digestId).orElse(digest);
            }
        }

        OutboxRecordResponse outboxDto = outbox == null ? null : OutboxRecordResponse.from(outbox);
        if (outboxDto != null && (effectiveTarget == null || effectiveTarget.isBlank())) {
            effectiveTarget = outboxDto.deliveryTarget();
        }
        ProactiveDigestResponse digestDto = digest == null ? null : ProactiveDigestResponse.from(digest);

        return new GenerateDigestActionResponse(
                primaryEventId,
                digestId,
                gateResult.sessionId(),
                gateResult.decision(),
                gateResult.reason(),
                effectiveChannel,
                effectiveTarget == null ? "" : effectiveTarget,
                outboxDto == null ? null : outboxDto.id(),
                outboxDto == null ? null : outboxDto.status(),
                outboxDto == null ? null : outboxDto.deliveryReceipt(),
                outboxDto == null ? null : outboxDto.lastError(),
                mergedEventIds,
                digestDto,
                outboxDto);
    }

    private SignalSourceRecord resolveTestSignalSource(String userId, String rawProjectId, String rawSourceId) {
        String sourceId = cleanBlank(rawSourceId);
        if (sourceId != null) {
            SignalSourceRecord owned = requireOwnedSource(sourceId, userId);
            String projectId = cleanBlank(rawProjectId);
            if (projectId != null && !projectId.equals(owned.projectId())) {
                verifyProjectOwnership(projectId, userId);
            }
            return owned;
        }

        String projectId = cleanBlank(rawProjectId);
        if (projectId != null) {
            verifyProjectOwnership(projectId, userId);
        } else {
            projectId = resolveFirstActiveProjectId(userId);
        }

        for (SignalSourceRecord existing : sourceRepository.listByProject(projectId, userId)) {
            if ("webhook".equalsIgnoreCase(existing.sourceType()) && BUILTIN_TEST_SOURCE_NAME.equals(existing.name())) {
                return existing;
            }
        }

        String id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        SignalSourceRecord created = new SignalSourceRecord(
                id,
                userId,
                projectId,
                "general-assistant",
                BUILTIN_TEST_SOURCE_NAME,
                "webhook",
                "webhook://" + id,
                "{}",
                null,
                false,
                null,
                null,
                now,
                now);
        sourceRepository.create(created);
        return created;
    }

    private String resolveFirstActiveProjectId(String userId) {
        if (projectRepository == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "project_id must not be blank");
        }
        List<ProjectRecord> projects = projectRepository.listByUser(userId, null);
        if (projects.isEmpty()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "No active project available; please specify project_id or create a project first");
        }
        return projects.stream()
                .filter(p -> !p.archived())
                .findFirst()
                .orElse(projects.getFirst())
                .id();
    }

    private DigestLookup buildDigestLookup(String userId) {
        Map<String, String> byEventId = new LinkedHashMap<>();
        Map<String, String> bySessionId = new LinkedHashMap<>();
        for (ProactiveDigestRecord d : digestRepository.listByUser(userId, 500, 0)) {
            if (d.eventId() != null && !d.eventId().isBlank()) {
                byEventId.putIfAbsent(d.eventId(), d.id());
            }
            if (d.sessionId() != null && !d.sessionId().isBlank()) {
                bySessionId.putIfAbsent(d.sessionId(), d.id());
            }
        }
        return new DigestLookup(byEventId, bySessionId);
    }

    private SignalEventResponse toEventResponse(
            SignalEventRecord ev, SignalSourceRecord source, double defaultThreshold, DigestLookup digestLookup) {
        double threshold = source == null
                ? defaultThreshold
                : RelevanceGate.resolveEffectiveThreshold(source.configJson(), defaultThreshold);
        String sourceName = source == null ? "" : source.name();
        String digestId = digestLookup.findDigestId(ev);
        return SignalEventResponse.from(ev, threshold, sourceName, digestId);
    }

    private double resolveDefaultThreshold() {
        return relevanceGate != null ? relevanceGate.getRelevanceThreshold() : RelevanceGate.DEFAULT_THRESHOLD;
    }

    private RelevanceGate requireRelevanceGate() {
        if (relevanceGate == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Relevance gate is unavailable");
        }
        return relevanceGate;
    }

    private NotificationOutboxRepository requireOutboxRepository() {
        if (outboxRepository == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Notification outbox repository is unavailable");
        }
        return outboxRepository;
    }

    private void verifyProjectOwnership(String projectId, String userId) {
        if (projectRepository == null) {
            return;
        }
        if (projectRepository.findByIdAndUser(projectId, userId).isEmpty()) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Project not found: " + projectId);
        }
    }

    private SignalSourceRecord requireOwnedSource(String sourceId, String userId) {
        return sourceRepository
                .findByIdAndUser(sourceId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Signal source not found: " + sourceId));
    }

    private List<SignalSourceRecord> listAllUserSources(String userId) {
        return listAllUserSourcesMap(userId).values().stream().toList();
    }

    private Map<String, SignalSourceRecord> listAllUserSourcesMap(String userId) {
        Map<String, SignalSourceRecord> byId = new LinkedHashMap<>();
        if (projectRepository != null) {
            for (ProjectRecord project : projectRepository.listByUser(userId, null)) {
                for (SignalSourceRecord source : sourceRepository.listByProject(project.id(), userId)) {
                    byId.put(source.id(), source);
                }
            }
        }
        for (SignalSourceRecord enabled : sourceRepository.listEnabled()) {
            if (Objects.equals(userId, enabled.userId())) {
                byId.putIfAbsent(enabled.id(), enabled);
            }
        }
        List<SignalSourceRecord> sorted = byId.values().stream()
                .sorted(Comparator.comparing(
                                SignalSourceRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
        Map<String, SignalSourceRecord> ordered = new LinkedHashMap<>();
        for (SignalSourceRecord s : sorted) {
            ordered.put(s.id(), s);
        }
        return ordered;
    }

    private String validateEndpointUrl(String sourceType, String rawUrl, String sourceId) {
        if ("webhook".equals(sourceType)) {
            if (rawUrl == null || rawUrl.isBlank()) {
                return "webhook://" + sourceId;
            }
            String trimmed = rawUrl.trim();
            if (trimmed.startsWith("webhook://")) {
                return trimmed;
            }
            return urlSafetyValidator.validatePublicHttpUrl(trimmed).toString();
        }
        return urlSafetyValidator.validatePublicHttpUrl(rawUrl).toString();
    }

    private static String normalizeAndValidateCron(String cronExpr) {
        if (cronExpr == null || cronExpr.isBlank()) {
            return null;
        }
        CronScheduleHelper.parseCron(cronExpr);
        return CronScheduleHelper.normalizeExpression(cronExpr);
    }

    private static String primaryDeliveryChannel(String configJson) {
        List<String> channels = RelevanceGate.extractDeliveryChannels(configJson);
        return (channels == null || channels.isEmpty()) ? "web" : channels.getFirst();
    }

    private static Map<String, Object> sanitizeConfigMap(String configJson) {
        if (configJson == null || configJson.isBlank() || "{}".equals(configJson)) {
            return Map.of();
        }
        try {
            Map<String, Object> raw = JsonUtils.fromJson(configJson, MAP_TYPE);
            Map<String, Object> sanitized = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : raw.entrySet()) {
                String lowerKey = entry.getKey().toLowerCase(Locale.ROOT);
                if ("secret".equals(lowerKey)) {
                    sanitized.put(
                            "has_secret",
                            entry.getValue() != null
                                    && !entry.getValue().toString().isBlank());
                } else if (SENSITIVE_CONFIG_KEYS.contains(lowerKey)) {
                    // Never leak secrets or session tokens in REST responses
                } else {
                    sanitized.put(entry.getKey(), entry.getValue());
                }
            }
            return sanitized;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static Map<String, Object> parsePayloadMap(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(payloadJson, MAP_TYPE);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private static JsonNode parseJsonSafe(String json) {
        if (json == null || json.isBlank()) {
            return JsonUtils.readTree("{}");
        }
        try {
            return JsonUtils.readTree(json);
        } catch (Exception ex) {
            return JsonUtils.readTree("{}");
        }
    }

    private static String textField(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return "";
        }
        return node.get(field).asText("").trim();
    }

    private static String stringObj(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String cleanBlank(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        return b == null ? "" : b.trim();
    }

    private record DigestLookup(Map<String, String> byEventId, Map<String, String> bySessionId) {
        String findDigestId(SignalEventRecord ev) {
            if (ev == null) {
                return null;
            }
            if (ev.id() != null && byEventId.containsKey(ev.id())) {
                return byEventId.get(ev.id());
            }
            if (ev.sessionId() != null && !ev.sessionId().isBlank()) {
                return bySessionId.get(ev.sessionId());
            }
            return null;
        }
    }

    private static String mergeSourceConfig(
            Map<String, Object> baseConfig,
            Map<String, Object> suppliedConfig,
            Double relevanceThreshold,
            String deliveryChannel,
            String deliveryTarget) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (suppliedConfig != null) {
            merged.putAll(suppliedConfig);
        } else if (baseConfig != null) {
            merged.putAll(baseConfig);
        }
        if (relevanceThreshold != null) {
            if (Double.isNaN(relevanceThreshold) || relevanceThreshold < 0.0 || relevanceThreshold > 1.0) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "relevance_threshold must be between 0.0 and 1.0");
            }
            merged.put("relevance_threshold", relevanceThreshold);
        }
        if (deliveryChannel != null && !deliveryChannel.isBlank()) {
            merged.put("delivery_channel", deliveryChannel.trim().toLowerCase(Locale.ROOT));
        }
        if (deliveryTarget != null) {
            String trimmedTarget = deliveryTarget.trim();
            if (trimmedTarget.isEmpty()) {
                merged.remove("delivery_target");
                merged.remove("recipient");
                merged.remove("external_chat_id");
                merged.remove("external_user_id");
            } else {
                merged.put("delivery_target", trimmedTarget);
            }
        }
        return merged.isEmpty() ? "{}" : JsonUtils.toJson(merged);
    }

    public record CreateSignalSourceRequest(
            @JsonProperty("project_id") String projectId,
            @JsonProperty("employee_id") String employeeId,
            String name,
            @JsonProperty("source_type") String sourceType,
            @JsonProperty("endpoint_url") String endpointUrl,
            Map<String, Object> config,
            @JsonProperty("cron_expr") String cronExpr,
            Boolean enabled,
            @JsonProperty("relevance_threshold") Double relevanceThreshold,
            @JsonProperty("delivery_channel") String deliveryChannel,
            @JsonProperty("delivery_target") String deliveryTarget) {}

    public record UpdateSignalSourceRequest(
            @JsonProperty("employee_id") String employeeId,
            String name,
            @JsonProperty("endpoint_url") String endpointUrl,
            Map<String, Object> config,
            @JsonProperty("cron_expr") String cronExpr,
            Boolean enabled,
            @JsonProperty("relevance_threshold") Double relevanceThreshold,
            @JsonProperty("delivery_channel") String deliveryChannel,
            @JsonProperty("delivery_target") String deliveryTarget) {}

    public record TestSignalRequest(
            @JsonProperty("project_id") String projectId,
            @JsonProperty("employee_id") String employeeId,
            @JsonProperty("source_id") String sourceId,
            String title,
            String content,
            String url,
            @JsonProperty("delivery_channel") String deliveryChannel,
            @JsonProperty("delivery_target") String deliveryTarget,
            @JsonProperty("bypass_threshold") Boolean bypassThreshold,
            @JsonProperty("dispatch_now") Boolean dispatchNow) {}

    public record GenerateDigestRequest(
            @JsonProperty("employee_id") String employeeId,
            @JsonProperty("delivery_channel") String deliveryChannel,
            @JsonProperty("delivery_target") String deliveryTarget,
            @JsonProperty("dispatch_now") Boolean dispatchNow) {}

    public record SummarizeEventsRequest(
            @JsonProperty("event_ids") List<String> eventIds,
            @JsonProperty("project_id") String projectId,
            @JsonProperty("employee_id") String employeeId,
            String title,
            @JsonProperty("delivery_channel") String deliveryChannel,
            @JsonProperty("delivery_target") String deliveryTarget,
            @JsonProperty("dispatch_now") Boolean dispatchNow) {}

    public record DispatchDigestRequest(
            @JsonProperty("channel_type") String channelType,
            @JsonProperty("delivery_target") String deliveryTarget,
            @JsonProperty("dispatch_now") Boolean dispatchNow) {}

    public record SignalSourceResponse(
            String id,
            @JsonProperty("user_id") String userId,
            @JsonProperty("project_id") String projectId,
            @JsonProperty("employee_id") String employeeId,
            String name,
            @JsonProperty("source_type") String sourceType,
            @JsonProperty("endpoint_url") String endpointUrl,
            Map<String, Object> config,
            @JsonProperty("cron_expr") String cronExpr,
            boolean enabled,
            @JsonProperty("last_polled_at") Instant lastPolledAt,
            @JsonProperty("last_fingerprint") String lastFingerprint,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("relevance_threshold") double relevanceThreshold,
            @JsonProperty("delivery_channel") String deliveryChannel,
            @JsonProperty("delivery_target") String deliveryTarget) {

        static SignalSourceResponse from(SignalSourceRecord r, double defaultThreshold) {
            double effectiveThreshold = RelevanceGate.resolveEffectiveThreshold(r.configJson(), defaultThreshold);
            String primaryChannel = primaryDeliveryChannel(r.configJson());
            String deliveryTarget = nullToEmpty(RelevanceGate.extractDeliveryTarget(r.configJson()));
            return new SignalSourceResponse(
                    r.id(),
                    r.userId(),
                    r.projectId(),
                    r.employeeId(),
                    r.name(),
                    r.sourceType(),
                    r.endpointUrl(),
                    sanitizeConfigMap(r.configJson()),
                    r.cronExpr(),
                    r.enabled(),
                    r.lastPolledAt(),
                    r.lastFingerprint(),
                    r.createdAt(),
                    r.updatedAt(),
                    effectiveThreshold,
                    primaryChannel,
                    deliveryTarget);
        }
    }

    public record SignalIngestionResponse(
            @JsonProperty("source_id") String sourceId,
            @JsonProperty("fetched_count") int fetchedCount,
            @JsonProperty("new_count") int newCount,
            @JsonProperty("deduplicated_count") int deduplicatedCount,
            @JsonProperty("triggered_count") int triggeredCount,
            @JsonProperty("skipped_count") int skippedCount,
            @JsonProperty("budget_exceeded_count") int budgetExceededCount,
            @JsonProperty("digest_ids") List<String> digestIds) {

        static SignalIngestionResponse from(SignalIngestionResult r) {
            return new SignalIngestionResponse(
                    r.sourceId(),
                    r.fetchedCount(),
                    r.newCount(),
                    r.deduplicatedCount(),
                    r.triggeredCount(),
                    r.skippedCount(),
                    r.budgetExceededCount(),
                    r.digestIds());
        }
    }

    public record SignalEventResponse(
            String id,
            @JsonProperty("source_id") String sourceId,
            @JsonProperty("content_hash") String contentHash,
            String title,
            String url,
            @JsonProperty("relevance_score") Double relevanceScore,
            @JsonProperty("gate_decision") String gateDecision,
            @JsonProperty("gate_reason") String gateReason,
            @JsonProperty("session_id") String sessionId,
            @JsonProperty("employee_id") String employeeId,
            @JsonProperty("processed_at") Instant processedAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("relevance_threshold") double relevanceThreshold,
            @JsonProperty("source_name") String sourceName,
            @JsonProperty("digest_id") String digestId) {

        static SignalEventResponse from(
                SignalEventRecord r, double relevanceThreshold, String sourceName, String digestId) {
            return new SignalEventResponse(
                    r.id(),
                    r.sourceId(),
                    r.contentHash(),
                    r.title(),
                    r.url(),
                    r.relevanceScore(),
                    r.gateDecision(),
                    r.gateReason(),
                    r.sessionId(),
                    r.employeeId(),
                    r.processedAt(),
                    r.createdAt(),
                    relevanceThreshold,
                    sourceName,
                    digestId);
        }
    }

    public record OutboxRecordResponse(
            String id,
            @JsonProperty("user_id") String userId,
            @JsonProperty("task_id") String taskId,
            @JsonProperty("digest_id") String digestId,
            String title,
            @JsonProperty("channel_type") String channelType,
            @JsonProperty("delivery_target") String deliveryTarget,
            String status,
            @JsonProperty("retry_count") int retryCount,
            @JsonProperty("max_retries") int maxRetries,
            @JsonProperty("last_error") String lastError,
            @JsonProperty("delivery_receipt") String deliveryReceipt,
            @JsonProperty("delivered_at") Instant deliveredAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        static OutboxRecordResponse from(NotificationOutboxRecord r) {
            JsonNode payload = parseJsonSafe(r.payloadJson());
            String digestId = cleanBlank(textField(payload, "digest_id"));
            String title = firstNonBlank(textField(payload, "title"), textField(payload, "task_name"));
            String target = firstNonBlank(
                    textField(payload, "delivery_target"),
                    firstNonBlank(
                            textField(payload, "recipient"),
                            firstNonBlank(
                                    textField(payload, "external_chat_id"), textField(payload, "external_user_id"))));
            return new OutboxRecordResponse(
                    r.id(),
                    r.userId(),
                    r.taskId(),
                    digestId,
                    title,
                    r.channelType(),
                    target,
                    r.status(),
                    r.retryCount(),
                    r.maxRetries(),
                    r.lastError(),
                    r.deliveryReceipt(),
                    r.deliveredAt(),
                    r.createdAt(),
                    r.updatedAt());
        }
    }

    public record GenerateDigestActionResponse(
            @JsonProperty("event_id") String eventId,
            @JsonProperty("digest_id") String digestId,
            @JsonProperty("session_id") String sessionId,
            String decision,
            String reason,
            @JsonProperty("delivery_channel") String deliveryChannel,
            @JsonProperty("delivery_target") String deliveryTarget,
            @JsonProperty("outbox_id") String outboxId,
            @JsonProperty("outbox_status") String outboxStatus,
            @JsonProperty("delivery_receipt") String deliveryReceipt,
            @JsonProperty("last_error") String lastError,
            @JsonProperty("merged_event_ids") List<String> mergedEventIds,
            ProactiveDigestResponse digest,
            OutboxRecordResponse outbox) {}

    public record ProactiveDigestResponse(
            String id,
            @JsonProperty("user_id") String userId,
            @JsonProperty("project_id") String projectId,
            @JsonProperty("employee_id") String employeeId,
            @JsonProperty("event_id") String eventId,
            @JsonProperty("session_id") String sessionId,
            String title,
            @JsonProperty("summary_markdown") String summaryMarkdown,
            String urgency,
            @JsonProperty("delivery_channel") String deliveryChannel,
            @JsonProperty("delivery_status") String deliveryStatus,
            @JsonProperty("delivered_at") Instant deliveredAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        static ProactiveDigestResponse from(ProactiveDigestRecord r) {
            return new ProactiveDigestResponse(
                    r.id(),
                    r.userId(),
                    r.projectId(),
                    r.employeeId(),
                    r.eventId(),
                    r.sessionId(),
                    r.title(),
                    r.summaryMarkdown(),
                    r.urgency(),
                    r.deliveryChannel(),
                    r.deliveryStatus(),
                    r.deliveredAt(),
                    r.createdAt(),
                    r.updatedAt());
        }
    }
}
