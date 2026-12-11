package com.waker.server.signal;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.runtime.scheduler.CronScheduleHelper;
import com.waker.runtime.signal.SignalIngestionResult;
import com.waker.runtime.signal.SignalWatcher;
import com.waker.runtime.signal.WebhookSignatureVerifier;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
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
 * deduplicated signal events, and employee-authored proactive digests.
 */
@RestController
@RequestMapping("/api")
public final class SignalController {

    private static final Set<String> SUPPORTED_SOURCE_TYPES = Set.of("rss", "git", "web_diff", "webhook");

    private final SignalSourceRepository sourceRepository;
    private final SignalEventRepository eventRepository;
    private final ProactiveDigestRepository digestRepository;
    private final SignalWatcher signalWatcher;
    private final UrlSafetyValidator urlSafetyValidator;
    private final ProjectRepository projectRepository;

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
        this.projectRepository = projectRepositoryProvider.getIfAvailable();
    }

    @GetMapping("/signals/sources")
    public List<SignalSourceResponse> listSources(
            @RequestParam(name = "project_id", required = false) String projectId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (projectId != null && !projectId.isBlank()) {
            verifyProjectOwnership(projectId, user.userId());
            return sourceRepository.listByProject(projectId.trim(), user.userId()).stream()
                    .map(SignalSourceResponse::from)
                    .toList();
        }
        return listAllUserSources(user.userId()).stream()
                .map(SignalSourceResponse::from)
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
        String configJson =
                request.config() == null || request.config().isEmpty() ? "{}" : JsonUtils.toJson(request.config());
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
        return SignalSourceResponse.from(record);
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
        String configJson = request.config() == null ? existing.configJson() : JsonUtils.toJson(request.config());
        String cronExpr =
                request.cronExpr() == null ? existing.cronExpr() : normalizeAndValidateCron(request.cronExpr());
        String employeeId =
                (request.employeeId() == null || request.employeeId().isBlank())
                        ? existing.employeeId()
                        : request.employeeId().trim();
        boolean enabled = request.enabled() == null ? existing.enabled() : request.enabled();

        sourceRepository.update(
                existing.id(), user.userId(), name, endpointUrl, configJson, cronExpr, employeeId, enabled);
        return SignalSourceResponse.from(requireOwnedSource(existing.id(), user.userId()));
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

        if (sourceId != null && !sourceId.isBlank()) {
            requireOwnedSource(sourceId.trim(), user.userId());
            return eventRepository.listBySource(sourceId.trim(), safeLimit, safeOffset).stream()
                    .filter(ev ->
                            decision == null || decision.isBlank() || decision.equalsIgnoreCase(ev.gateDecision()))
                    .map(SignalEventResponse::from)
                    .toList();
        }

        Set<String> ownedSourceIds = listAllUserSources(user.userId()).stream()
                .map(SignalSourceRecord::id)
                .collect(java.util.stream.Collectors.toSet());
        if (ownedSourceIds.isEmpty()) {
            return List.of();
        }

        if (decision != null && !decision.isBlank()) {
            return eventRepository.listByGateDecision(decision.trim(), safeLimit).stream()
                    .filter(ev -> ownedSourceIds.contains(ev.sourceId()))
                    .map(SignalEventResponse::from)
                    .toList();
        }

        List<SignalEventRecord> aggregated = new ArrayList<>();
        for (String ownedId : ownedSourceIds) {
            aggregated.addAll(eventRepository.listBySource(ownedId, safeLimit, 0));
        }
        return aggregated.stream()
                .sorted(Comparator.comparing(
                                SignalEventRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .map(SignalEventResponse::from)
                .toList();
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
        return byId.values().stream()
                .sorted(Comparator.comparing(
                                SignalSourceRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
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

    private static Map<String, Object> sanitizeConfigMap(String configJson) {
        if (configJson == null || configJson.isBlank() || "{}".equals(configJson)) {
            return Map.of();
        }
        try {
            Map<String, Object> raw = JsonUtils.fromJson(configJson, new TypeReference<>() {});
            Map<String, Object> sanitized = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : raw.entrySet()) {
                if ("secret".equalsIgnoreCase(entry.getKey())) {
                    sanitized.put(
                            "has_secret",
                            entry.getValue() != null
                                    && !entry.getValue().toString().isBlank());
                } else {
                    sanitized.put(entry.getKey(), entry.getValue());
                }
            }
            return sanitized;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    public record CreateSignalSourceRequest(
            @JsonProperty("project_id") String projectId,
            @JsonProperty("employee_id") String employeeId,
            String name,
            @JsonProperty("source_type") String sourceType,
            @JsonProperty("endpoint_url") String endpointUrl,
            Map<String, Object> config,
            @JsonProperty("cron_expr") String cronExpr,
            Boolean enabled) {}

    public record UpdateSignalSourceRequest(
            @JsonProperty("employee_id") String employeeId,
            String name,
            @JsonProperty("endpoint_url") String endpointUrl,
            Map<String, Object> config,
            @JsonProperty("cron_expr") String cronExpr,
            Boolean enabled) {}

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
            @JsonProperty("updated_at") Instant updatedAt) {

        static SignalSourceResponse from(SignalSourceRecord r) {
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
                    r.updatedAt());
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
            @JsonProperty("created_at") Instant createdAt) {

        static SignalEventResponse from(SignalEventRecord r) {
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
                    r.createdAt());
        }
    }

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
