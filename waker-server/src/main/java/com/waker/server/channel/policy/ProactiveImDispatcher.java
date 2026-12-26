package com.waker.server.channel.policy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.server.channel.core.ChannelAdapter;
import com.waker.server.channel.core.ChannelService;
import com.waker.storage.channel.ChannelConnectionRecord;
import com.waker.storage.channel.ChannelConnectionRepository;
import com.waker.storage.channel.ChannelThreadBindingRecord;
import com.waker.storage.channel.ChannelThreadBindingRepository;
import com.waker.storage.scheduler.NotificationOutboxRecord;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.signal.ProactiveDigestRecord;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
 * Consumes pending IM entries from {@link NotificationOutboxRepository}, delivers proactive briefings to the user's
 * connected DingTalk/Feishu/WeChat or personal DWS targets, verifies non-empty delivery receipts, updates
 * {@link ChannelThreadBindingRepository} and {@link ProactiveSessionTracker} so subsequent user replies wake up
 * the exact S09 {@code sessionId}, and updates delivery status in {@link ProactiveDigestRepository}.
 */
public final class ProactiveImDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ProactiveImDispatcher.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    public static final int DEFAULT_MAX_OUTBOX_RETRIES = 5;
    public static final Duration DEFAULT_RETRY_BACKOFF = Duration.ofSeconds(30);
    public static final Duration MAX_RETRY_BACKOFF = Duration.ofSeconds(600);
    private static final List<String> KNOWN_IM_PROVIDERS = List.of("dingtalk", "feishu", "wechat");
    private static final Set<String> VIRTUAL_FANOUT_CHANNELS = Set.of("web", "auto", "im", "all", "web_only");

    public record DispatchResult(int processedCount, int sentCount, int failedCount, int skippedCount) {}

    private enum EntryOutcome {
        SENT,
        FAILED,
        SKIPPED
    }

    private record DeliveryTarget(
            String externalChatId,
            String externalUserId,
            String sessionWebhook,
            String contextToken,
            boolean explicitTarget,
            boolean preferOpenApi,
            String targetType) {}

    private final NotificationOutboxRepository outboxRepository;
    private final ProactiveDigestRepository digestRepository;
    private final ChannelConnectionRepository connectionRepository;
    private final ChannelThreadBindingRepository threadBindingRepository;
    private final ThreadMetaRepository threadMetaRepository;
    private final ChannelService channelService;
    private final ProactiveSessionTracker sessionTracker;
    private final Clock clock;
    private final DwsDirectSender dwsDirectSender;
    private final ReentrantLock dispatchLock = new ReentrantLock();

    public ProactiveImDispatcher(
            NotificationOutboxRepository outboxRepository,
            ProactiveDigestRepository digestRepository,
            ChannelConnectionRepository connectionRepository,
            ChannelThreadBindingRepository threadBindingRepository,
            ThreadMetaRepository threadMetaRepository,
            ChannelService channelService,
            ProactiveSessionTracker sessionTracker,
            Clock clock) {
        this(
                outboxRepository,
                digestRepository,
                connectionRepository,
                threadBindingRepository,
                threadMetaRepository,
                channelService,
                sessionTracker,
                clock,
                null);
    }

    public ProactiveImDispatcher(
            NotificationOutboxRepository outboxRepository,
            ProactiveDigestRepository digestRepository,
            ChannelConnectionRepository connectionRepository,
            ChannelThreadBindingRepository threadBindingRepository,
            ThreadMetaRepository threadMetaRepository,
            ChannelService channelService,
            ProactiveSessionTracker sessionTracker,
            Clock clock,
            DwsDirectSender dwsDirectSender) {
        this.outboxRepository = Objects.requireNonNull(outboxRepository, "outboxRepository must not be null");
        this.digestRepository = Objects.requireNonNull(digestRepository, "digestRepository must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.threadBindingRepository =
                Objects.requireNonNull(threadBindingRepository, "threadBindingRepository must not be null");
        this.threadMetaRepository = threadMetaRepository;
        this.channelService = Objects.requireNonNull(channelService, "channelService must not be null");
        this.sessionTracker = Objects.requireNonNull(sessionTracker, "sessionTracker must not be null");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.dwsDirectSender = dwsDirectSender;
    }

    public DispatchResult dispatchPendingOutbox(int limit) {
        if (!dispatchLock.tryLock()) {
            return new DispatchResult(0, 0, 0, 0);
        }
        try {
            Instant now = clock.instant();
            Set<String> dispatchableChannels = new LinkedHashSet<>(VIRTUAL_FANOUT_CHANNELS);
            List<String> runningImProviders = resolveRunningImProviders();
            dispatchableChannels.addAll(runningImProviders);
            if (dwsDirectSender != null) {
                dispatchableChannels.add("dws");
            }

            List<NotificationOutboxRecord> pending = outboxRepository.listDispatchable(
                    limit, dispatchableChannels, DEFAULT_MAX_OUTBOX_RETRIES, now.minus(DEFAULT_RETRY_BACKOFF));
            int processed = 0;
            int sent = 0;
            int failed = 0;
            int skipped = 0;

            for (NotificationOutboxRecord entry : pending) {
                if ("failed".equalsIgnoreCase(entry.status()) && entry.retryCount() > 0) {
                    Instant updated = entry.updatedAt() != null ? entry.updatedAt() : entry.createdAt();
                    Duration backoff = computeRetryBackoff(entry.retryCount());
                    if (updated != null && now.isBefore(updated.plus(backoff))) {
                        skipped++;
                        continue;
                    }
                }
                EntryOutcome outcome = dispatchSingleOutboxEntry(entry, runningImProviders, false);
                switch (outcome) {
                    case SENT -> {
                        processed++;
                        sent++;
                    }
                    case FAILED -> {
                        processed++;
                        failed++;
                    }
                    case SKIPPED -> skipped++;
                }
            }
            return new DispatchResult(processed, sent, failed, skipped);
        } finally {
            dispatchLock.unlock();
        }
    }

    /**
     * Immediately dispatches a specific outbox record bypassing retry backoff and persists the delivery outcome.
     */
    public NotificationOutboxRecord dispatchOutboxById(String outboxId) {
        NotificationOutboxRecord entry = outboxRepository
                .findById(outboxId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Outbox record not found: " + outboxId));
        dispatchLock.lock();
        try {
            dispatchSingleOutboxEntry(entry, resolveRunningImProviders(), true);
        } finally {
            dispatchLock.unlock();
        }
        return outboxRepository
                .findById(outboxId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Outbox record not found: " + outboxId));
    }

    /**
     * Enqueues or resets a deterministic outbox entry for manual digest delivery and optionally dispatches it now.
     */
    public NotificationOutboxRecord enqueueAndDispatchDigest(
            ProactiveDigestRecord digest, String channelType, String deliveryTarget, boolean dispatchNow) {
        Objects.requireNonNull(digest, "digest must not be null");
        String channel = (channelType != null && !channelType.isBlank())
                ? channelType.trim().toLowerCase(Locale.ROOT)
                : ((digest.deliveryChannel() != null
                                && !digest.deliveryChannel().isBlank())
                        ? digest.deliveryChannel().trim().toLowerCase(Locale.ROOT)
                        : "web");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("digest_id", digest.id());
        payload.put("session_id", digest.sessionId());
        payload.put("project_id", digest.projectId());
        payload.put("employee_id", digest.employeeId());
        payload.put("title", digest.title());
        payload.put("urgency", digest.urgency());
        payload.put("summary_markdown", digest.summaryMarkdown());
        applyExplicitTargetToPayload(payload, channel, deliveryTarget);
        String payloadJson = JsonUtils.toJson(payload);

        String outboxId = NotificationOutboxRepository.deterministicId("digest", digest.id(), channel);
        if (outboxRepository.findById(outboxId).isPresent()) {
            outboxRepository.resetForRetry(outboxId, channel, payloadJson);
        } else {
            Instant now = clock.instant();
            outboxRepository.enqueueIfAbsent(new NotificationOutboxRecord(
                    outboxId, digest.userId(), null, channel, payloadJson, "pending", 0, null, now, now));
        }

        if (dispatchNow) {
            return dispatchOutboxById(outboxId);
        }
        return outboxRepository.findById(outboxId).orElseThrow();
    }

    /**
     * Dispatches a specific {@link ProactiveDigestRecord} directly to the user's connected IM target
     * (used by manual trigger APIs or tests). When the digest's stored deliveryChannel is {@code web} or {@code auto},
     * automatically fans out to any running IM channel connected by the user.
     */
    public boolean dispatchDigest(ProactiveDigestRecord digest) {
        Objects.requireNonNull(digest, "digest must not be null");
        String channel = digest.deliveryChannel() == null
                ? ""
                : digest.deliveryChannel().trim().toLowerCase(Locale.ROOT);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("digest_id", digest.id());
        payload.put("session_id", digest.sessionId());
        payload.put("project_id", digest.projectId());
        payload.put("employee_id", digest.employeeId());
        payload.put("title", digest.title());
        payload.put("urgency", digest.urgency());
        payload.put("summary_markdown", digest.summaryMarkdown());
        JsonNode payloadNode = JsonUtils.readTree(JsonUtils.toJson(payload));

        if (channel.isEmpty() || VIRTUAL_FANOUT_CHANNELS.contains(channel)) {
            boolean anyDelivered = false;
            for (String provider : resolveRunningImProviders()) {
                try {
                    String receipt = deliverDigestPayload(digest.userId(), provider, payloadNode);
                    if (receipt != null && !receipt.isBlank()) {
                        anyDelivered = true;
                    }
                } catch (Exception ex) {
                    log.warn(
                            "Failed to fan-out digestId={} to IM provider={}: {}",
                            digest.id(),
                            provider,
                            ex.getMessage());
                }
            }
            return anyDelivered;
        }

        if ("dws".equals(channel)) {
            if (dwsDirectSender == null) {
                return false;
            }
            String receipt = deliverDwsPayload(digest.userId(), payloadNode, clock.instant());
            return receipt != null && !receipt.isBlank();
        }

        Optional<ChannelAdapter> adapterOpt = channelService.findAdapter(channel);
        if (adapterOpt.isEmpty() || !adapterOpt.get().isRunning()) {
            return false;
        }
        String receipt = deliverDigestPayload(digest.userId(), channel, payloadNode);
        return receipt != null && !receipt.isBlank();
    }

    public static Duration computeRetryBackoff(int retryCount) {
        if (retryCount <= 0) {
            return Duration.ZERO;
        }
        long shift = Math.min(retryCount - 1, 10);
        long seconds = DEFAULT_RETRY_BACKOFF.toSeconds() * (1L << shift);
        return Duration.ofSeconds(Math.min(seconds, MAX_RETRY_BACKOFF.toSeconds()));
    }

    public static boolean isGroupTargetId(String target) {
        if (target == null || target.isBlank()) {
            return false;
        }
        String trimmed = target.trim();
        return trimmed.startsWith("cid") || trimmed.startsWith("oc_") || trimmed.startsWith("on_");
    }

    public static void applyExplicitTargetToPayload(
            Map<String, Object> payload, String channel, String deliveryTarget) {
        if (deliveryTarget == null || deliveryTarget.isBlank()) {
            return;
        }
        String trimmed = deliveryTarget.trim();
        payload.put("delivery_target", trimmed);
        if ("dws".equalsIgnoreCase(channel)) {
            payload.put("recipient", trimmed);
        } else if (isGroupTargetId(trimmed)) {
            payload.put("external_chat_id", trimmed);
        } else {
            payload.put("external_user_id", trimmed);
        }
    }

    private EntryOutcome dispatchSingleOutboxEntry(
            NotificationOutboxRecord entry, List<String> runningImProviders, boolean failIfAdapterUnavailable) {
        String channel =
                entry.channelType() == null ? "" : entry.channelType().trim().toLowerCase(Locale.ROOT);
        Instant now = clock.instant();
        JsonNode payload = parseJsonSafe(entry.payloadJson());
        String refId = firstNonBlank(textField(payload, "digest_id"), firstNonBlank(entry.taskId(), entry.id()));

        if ("web_only".equals(channel)) {
            markWebDigestDeliveredIfPresent(entry);
            outboxRepository.markSent(entry.id(), "web_only:" + refId, now);
            return EntryOutcome.SENT;
        }
        if ("web".equals(channel) || "auto".equals(channel)) {
            List<String> receipts = fanoutBestEffortToConnectedIm(entry, runningImProviders);
            String receipt = receipts.isEmpty() ? "web:" + refId : String.join(",", receipts);
            markWebDigestDeliveredIfPresent(entry);
            outboxRepository.markSent(entry.id(), receipt, now);
            return EntryOutcome.SENT;
        }
        if ("im".equals(channel) || "all".equals(channel)) {
            List<String> receipts = fanoutBestEffortToConnectedIm(entry, runningImProviders);
            if (!receipts.isEmpty()) {
                outboxRepository.markSent(entry.id(), String.join(",", receipts), now);
                return EntryOutcome.SENT;
            }
            outboxRepository.markFailed(
                    entry.id(), "No active connected IM target with receipt found for userId=" + entry.userId());
            return EntryOutcome.FAILED;
        }
        if ("dws".equals(channel)) {
            if (dwsDirectSender == null) {
                if (!failIfAdapterUnavailable) {
                    return EntryOutcome.SKIPPED;
                }
                outboxRepository.markFailed(entry.id(), "DWS direct sender is unavailable");
                return EntryOutcome.FAILED;
            }
            try {
                String receipt = deliverDwsPayload(entry.userId(), payload, now);
                if (receipt == null || receipt.isBlank()) {
                    throw new IllegalStateException("Empty delivery receipt returned by channel=dws");
                }
                outboxRepository.markSent(entry.id(), receipt, now);
                return EntryOutcome.SENT;
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                outboxRepository.markFailed(entry.id(), msg);
                log.warn("Failed to dispatch DWS outbox id={}: {}", entry.id(), msg);
                return EntryOutcome.FAILED;
            }
        }

        Optional<ChannelAdapter> adapterOpt = channelService.findAdapter(channel);
        if (adapterOpt.isEmpty() || !adapterOpt.get().isRunning()) {
            if (!failIfAdapterUnavailable) {
                return EntryOutcome.SKIPPED;
            }
            outboxRepository.markFailed(entry.id(), "IM channel adapter is not running: " + channel);
            return EntryOutcome.FAILED;
        }
        try {
            String receipt = dispatchImOutboxEntry(entry.userId(), channel, payload);
            if (receipt == null || receipt.isBlank()) {
                throw new IllegalStateException("Empty delivery receipt returned by channel=" + channel);
            }
            outboxRepository.markSent(entry.id(), receipt, now);
            return EntryOutcome.SENT;
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            outboxRepository.markFailed(entry.id(), msg);
            log.warn("Failed to dispatch IM outbox id={} channel={}: {}", entry.id(), channel, msg);
            return EntryOutcome.FAILED;
        }
    }

    private String deliverDwsPayload(String userId, JsonNode payload, Instant now) {
        String recipient = firstNonBlank(textField(payload, "recipient"), textField(payload, "delivery_target"));
        String formattedText = formatOutboxTextForDws(payload);
        String receipt = dwsDirectSender.sendDmWithReceipt(userId, recipient, formattedText);
        if (receipt == null || receipt.isBlank()) {
            throw new IllegalStateException("Empty delivery receipt returned by channel=dws");
        }
        String digestId = textField(payload, "digest_id");
        String sessionId = textField(payload, "session_id");
        String employeeId = firstNonBlank(textField(payload, "employee_id"), "general-assistant");
        if (!sessionId.isEmpty()) {
            sessionTracker.recordOutbound("dws", receipt, userId, recipient, sessionId, employeeId, digestId);
        }
        if (!digestId.isEmpty()) {
            digestRepository.updateDeliveryStatus(digestId, "delivered", now);
        }
        log.info("Dispatched proactive outbox via DWS userId={} recipient={} digestId={}", userId, recipient, digestId);
        return receipt;
    }

    private List<String> resolveRunningImProviders() {
        return KNOWN_IM_PROVIDERS.stream()
                .filter(p -> channelService
                        .findAdapter(p)
                        .map(ChannelAdapter::isRunning)
                        .orElse(false))
                .toList();
    }

    private List<String> fanoutBestEffortToConnectedIm(
            NotificationOutboxRecord entry, List<String> runningImProviders) {
        if (runningImProviders.isEmpty()
                || entry.userId() == null
                || entry.userId().isBlank()) {
            return List.of();
        }
        JsonNode payload = parseJsonSafe(entry.payloadJson());
        List<String> receipts = new ArrayList<>();
        for (String provider : runningImProviders) {
            try {
                String receipt = dispatchImOutboxEntry(entry.userId(), provider, payload);
                if (receipt != null && !receipt.isBlank()) {
                    receipts.add(provider + ":" + receipt);
                }
            } catch (Exception ex) {
                log.warn(
                        "Best-effort IM fan-out failed for outbox id={} provider={}: {}",
                        entry.id(),
                        provider,
                        ex.getMessage());
            }
        }
        return receipts;
    }

    private void markWebDigestDeliveredIfPresent(NotificationOutboxRecord entry) {
        JsonNode payload = parseJsonSafe(entry.payloadJson());
        String digestId = textField(payload, "digest_id");
        if (!digestId.isEmpty()) {
            Optional<ProactiveDigestRecord> existing = digestRepository.findById(digestId);
            if (existing.isPresent()
                    && "pending".equalsIgnoreCase(existing.get().deliveryStatus())) {
                digestRepository.updateDeliveryStatus(digestId, "delivered", clock.instant());
            }
        }
    }

    private String dispatchImOutboxEntry(String userId, String channel, JsonNode payload) {
        if (payload.hasNonNull("digest_id") || payload.hasNonNull("session_id")) {
            return deliverDigestPayload(userId, channel, payload);
        }
        return deliverScheduledTaskPayload(userId, channel, payload);
    }

    private String deliverDigestPayload(String userId, String channel, JsonNode payload) {
        String digestId = textField(payload, "digest_id");
        String sessionId = textField(payload, "session_id");
        String employeeId = textField(payload, "employee_id");
        if (employeeId.isEmpty()) {
            employeeId = "general-assistant";
        }
        String title = textField(payload, "title");
        if (title.isEmpty()) {
            title = "Waker Proactive Briefing";
        }
        String urgency = textField(payload, "urgency");
        if (urgency.isEmpty()) {
            urgency = "normal";
        }
        String summaryMarkdown = textField(payload, "summary_markdown");

        DeliveryTarget target = resolveDeliveryTarget(userId, channel, payload)
                .orElseThrow(() -> new IllegalStateException(
                        "No connected IM target found for userId=" + userId + ", channel=" + channel));

        String formattedText = formatDigestMessage(title, employeeId, urgency, summaryMarkdown, digestId, sessionId);
        Map<String, Object> outboundMeta = new LinkedHashMap<>();
        outboundMeta.put("title", title);
        if (target.sessionWebhook() != null && !target.sessionWebhook().isBlank()) {
            outboundMeta.put("session_webhook", target.sessionWebhook());
        }
        if (target.contextToken() != null && !target.contextToken().isBlank()) {
            outboundMeta.put("context_token", target.contextToken());
        }
        if (!sessionId.isEmpty()) {
            outboundMeta.put("session_id", sessionId);
        }
        if (!digestId.isEmpty()) {
            outboundMeta.put("digest_id", digestId);
        }
        outboundMeta.put("employee_id", employeeId);
        outboundMeta.put("explicit_target", target.explicitTarget());
        outboundMeta.put("prefer_openapi", target.preferOpenApi());
        if (target.targetType() != null && !target.targetType().isBlank()) {
            outboundMeta.put("target_type", target.targetType());
        }

        String bindingChatId = firstNonBlank(target.externalChatId(), target.externalUserId());
        String existingThreadId = null;
        if (!sessionId.isEmpty() && !bindingChatId.isEmpty()) {
            existingThreadId = threadBindingRepository
                    .findByChannelAndExternal(channel, bindingChatId, target.externalUserId())
                    .map(ChannelThreadBindingRecord::threadId)
                    .orElse(null);
        }

        OutboundMessage outbound = new OutboundMessage(
                channel,
                target.externalChatId(),
                target.externalUserId(),
                null,
                formattedText,
                existingThreadId,
                List.of(),
                outboundMeta);

        String outboundMessageId = channelService.sendDirectWithReceipt(outbound);
        if (outboundMessageId == null || outboundMessageId.isBlank()) {
            throw new IllegalStateException("Empty delivery receipt returned by channel=" + channel);
        }
        bindProactiveSessionToChat(userId, channel, target, bindingChatId, sessionId, employeeId, digestId, title);
        if (!sessionId.isEmpty()) {
            sessionTracker.recordOutbound(
                    channel, outboundMessageId, userId, bindingChatId, sessionId, employeeId, digestId);
        }
        if (!digestId.isEmpty()) {
            digestRepository.updateDeliveryStatus(digestId, "delivered", clock.instant());
        }
        log.info(
                "Dispatched proactive digest to IM channel={} userId={} chatId={} targetUser={} sessionId={} employeeId={}",
                channel,
                userId,
                target.externalChatId(),
                target.externalUserId(),
                sessionId,
                employeeId);
        return outboundMessageId;
    }

    private String deliverScheduledTaskPayload(String userId, String channel, JsonNode payload) {
        DeliveryTarget target = resolveDeliveryTarget(userId, channel, payload)
                .orElseThrow(() -> new IllegalStateException(
                        "No connected IM target found for userId=" + userId + ", channel=" + channel));
        String taskName = textField(payload, "task_name");
        String md = formatScheduledTaskMessage(payload);

        Map<String, Object> outboundMeta = new LinkedHashMap<>();
        outboundMeta.put("title", taskName.isEmpty() ? "Waker Scheduled Task" : taskName);
        if (target.sessionWebhook() != null && !target.sessionWebhook().isBlank()) {
            outboundMeta.put("session_webhook", target.sessionWebhook());
        }
        if (target.contextToken() != null && !target.contextToken().isBlank()) {
            outboundMeta.put("context_token", target.contextToken());
        }
        outboundMeta.put("explicit_target", target.explicitTarget());
        outboundMeta.put("prefer_openapi", target.preferOpenApi());
        if (target.targetType() != null && !target.targetType().isBlank()) {
            outboundMeta.put("target_type", target.targetType());
        }

        String receipt = channelService.sendDirectWithReceipt(new OutboundMessage(
                channel, target.externalChatId(), target.externalUserId(), null, md, null, List.of(), outboundMeta));
        if (receipt == null || receipt.isBlank()) {
            throw new IllegalStateException("Empty delivery receipt returned by channel=" + channel);
        }
        return receipt;
    }

    private Optional<DeliveryTarget> resolveDeliveryTarget(String userId, String channel, JsonNode payload) {
        String rawDeliveryTarget = textField(payload, "delivery_target");
        String rawExplicitChatId = textField(payload, "external_chat_id");
        String rawExplicitUserId = textField(payload, "external_user_id");
        String rawRecipient = textField(payload, "recipient");

        boolean hasExplicitTarget = !rawDeliveryTarget.isEmpty()
                || !rawExplicitChatId.isEmpty()
                || !rawExplicitUserId.isEmpty()
                || !rawRecipient.isEmpty();

        if (hasExplicitTarget) {
            return resolveExplicitDeliveryTarget(
                    userId, channel, rawDeliveryTarget, rawExplicitChatId, rawExplicitUserId, rawRecipient);
        }

        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        List<ChannelConnectionRecord> connections =
                connectionRepository.listConnectedByOwnerAndProvider(userId, channel);
        List<ChannelThreadBindingRecord> userBindings = threadBindingRepository.listByUser(userId).stream()
                .filter(b -> channel.equalsIgnoreCase(b.channelType()))
                .toList();
        if (connections.isEmpty() && userBindings.isEmpty()) {
            return Optional.empty();
        }
        ChannelConnectionRecord primaryConn = connections.isEmpty() ? null : connections.get(0);
        Map<String, Object> connMeta = primaryConn == null ? Map.of() : parseMap(primaryConn.metadataJson());
        String preferredGroupName = stringObj(connMeta.get("notification_group_name"));

        ChannelThreadBindingRecord matchedBinding = null;
        if (!preferredGroupName.isEmpty()) {
            matchedBinding = userBindings.stream()
                    .filter(b -> {
                        Map<String, Object> bMeta = parseMap(b.metadataJson());
                        String wsName = stringObj(bMeta.get("workspace_name"));
                        return preferredGroupName.equalsIgnoreCase(wsName);
                    })
                    .findFirst()
                    .orElse(null);
        }
        if (matchedBinding == null && !userBindings.isEmpty()) {
            matchedBinding = userBindings.get(0);
        }

        if (matchedBinding != null) {
            Map<String, Object> bMeta = parseMap(matchedBinding.metadataJson());
            String webhook =
                    firstNonBlank(stringObj(bMeta.get("session_webhook")), stringObj(connMeta.get("session_webhook")));
            String ctxToken =
                    firstNonBlank(stringObj(bMeta.get("context_token")), stringObj(connMeta.get("context_token")));
            String primaryAccountId = primaryConn == null ? "" : stringObj(primaryConn.externalAccountId());

            if ("dingtalk".equals(channel) && preferredGroupName.isEmpty() && !primaryAccountId.isEmpty()) {
                return Optional.of(new DeliveryTarget(
                        matchedBinding.externalChatId(), primaryAccountId, webhook, ctxToken, false, true, "user"));
            }
            String targetType =
                    ("dingtalk".equals(channel) && isGroupTargetId(matchedBinding.externalChatId())) ? "group" : "";
            return Optional.of(new DeliveryTarget(
                    matchedBinding.externalChatId(),
                    matchedBinding.externalUserId(),
                    webhook,
                    ctxToken,
                    false,
                    "group".equals(targetType),
                    targetType));
        }

        if (primaryConn == null) {
            return Optional.empty();
        }
        String fallbackAccountId = stringObj(primaryConn.externalAccountId());
        String fallbackChatId = firstNonBlank(stringObj(connMeta.get("last_chat_id")), fallbackAccountId);
        if (fallbackChatId.isEmpty() && fallbackAccountId.isEmpty()) {
            return Optional.empty();
        }
        boolean preferDingTalkOpenApi = "dingtalk".equals(channel) && !fallbackAccountId.isEmpty();
        return Optional.of(new DeliveryTarget(
                preferDingTalkOpenApi ? "" : fallbackChatId,
                fallbackAccountId,
                stringObj(connMeta.get("session_webhook")),
                stringObj(connMeta.get("context_token")),
                false,
                preferDingTalkOpenApi,
                preferDingTalkOpenApi ? "user" : ""));
    }

    private Optional<DeliveryTarget> resolveExplicitDeliveryTarget(
            String userId,
            String channel,
            String rawDeliveryTarget,
            String rawExplicitChatId,
            String rawExplicitUserId,
            String rawRecipient) {
        String targetChatId = "";
        String targetUserId = "";
        String targetType;

        if (!rawDeliveryTarget.isEmpty()) {
            if (isGroupTargetId(rawDeliveryTarget)) {
                targetType = "group";
                targetChatId = rawDeliveryTarget;
            } else {
                targetType = "user";
                targetUserId = rawDeliveryTarget;
            }
        } else if (!rawExplicitChatId.isEmpty() && rawExplicitUserId.isEmpty() && rawRecipient.isEmpty()) {
            if ("feishu".equals(channel)) {
                targetType = isGroupTargetId(rawExplicitChatId) ? "group" : "user";
                targetChatId = rawExplicitChatId;
            } else if ("dingtalk".equals(channel)) {
                if (isGroupTargetId(rawExplicitChatId)) {
                    targetType = "group";
                    targetChatId = rawExplicitChatId;
                } else {
                    targetType = "user";
                    targetUserId = rawExplicitChatId;
                }
            } else {
                targetType = "group";
                targetChatId = rawExplicitChatId;
            }
        } else {
            String explicitUser = firstNonBlank(rawExplicitUserId, rawRecipient);
            if ("feishu".equals(channel) && !rawExplicitChatId.isEmpty()) {
                targetType = "group";
                targetChatId = rawExplicitChatId;
                targetUserId = explicitUser;
            } else if ("wechat".equals(channel)) {
                targetType = !rawExplicitChatId.isEmpty() ? "group" : "user";
                targetChatId = rawExplicitChatId;
                targetUserId = explicitUser;
            } else {
                targetType = "user";
                targetUserId = explicitUser;
            }
        }

        if ("dingtalk".equals(channel)) {
            // Never fall back to stale session_webhook or another binding for explicit DingTalk targets
            return Optional.of(new DeliveryTarget(targetChatId, targetUserId, "", "", true, true, targetType));
        }

        String contextToken = "";
        if ("wechat".equals(channel) && userId != null && !userId.isBlank()) {
            final String matchChat = targetChatId;
            final String matchUser = targetUserId;
            contextToken = threadBindingRepository.listByUser(userId).stream()
                    .filter(b -> "wechat".equalsIgnoreCase(b.channelType()))
                    .filter(b -> (!matchChat.isEmpty() && matchChat.equals(b.externalChatId()))
                            || (!matchUser.isEmpty() && matchUser.equals(b.externalUserId())))
                    .map(b -> stringObj(parseMap(b.metadataJson()).get("context_token")))
                    .filter(t -> !t.isEmpty())
                    .findFirst()
                    .orElse("");
        }
        return Optional.of(new DeliveryTarget(targetChatId, targetUserId, "", contextToken, true, false, targetType));
    }

    private ChannelThreadBindingRecord bindProactiveSessionToChat(
            String userId,
            String channel,
            DeliveryTarget target,
            String bindingChatId,
            String sessionId,
            String employeeId,
            String digestId,
            String title) {
        if (sessionId == null || sessionId.isBlank() || bindingChatId == null || bindingChatId.isBlank()) {
            return null;
        }
        Optional<ChannelThreadBindingRecord> existingOpt =
                threadBindingRepository.findByChannelAndExternal(channel, bindingChatId, target.externalUserId());

        String threadId;
        Map<String, Object> meta;
        if (existingOpt.isPresent()) {
            threadId = existingOpt.get().threadId();
            meta = parseMap(existingOpt.get().metadataJson());
        } else {
            threadId = UUID.randomUUID().toString();
            meta = new LinkedHashMap<>();
            if (threadMetaRepository != null) {
                Instant now = clock.instant();
                threadMetaRepository.create(new ThreadMetaRecord(
                        threadId,
                        userId,
                        null,
                        title,
                        employeeId,
                        "idle",
                        0L,
                        "{}",
                        JsonUtils.toJson(Map.of(
                                "source", "proactive_im",
                                "channel_type", channel,
                                "proactive_session_id", sessionId)),
                        null,
                        now,
                        now));
            }
        }

        Map<String, Object> employeeThreads = extractNestedMap(meta.get("employee_threads"));
        Map<String, Object> empSlot = new LinkedHashMap<>();
        empSlot.put("thread_id", threadId);
        empSlot.put("session_id", sessionId);
        employeeThreads.put(employeeId, empSlot);
        meta.put("employee_threads", employeeThreads);
        meta.put("last_proactive_session_id", sessionId);
        if (digestId != null && !digestId.isBlank()) {
            meta.put("last_digest_id", digestId);
        }
        if (target.sessionWebhook() != null && !target.sessionWebhook().isBlank()) {
            meta.put("session_webhook", target.sessionWebhook());
        }
        if (target.contextToken() != null && !target.contextToken().isBlank()) {
            meta.put("context_token", target.contextToken());
        }

        return threadBindingRepository.upsert(
                userId,
                channel,
                bindingChatId,
                target.externalUserId(),
                threadId,
                sessionId,
                employeeId,
                JsonUtils.toJson(meta));
    }

    private static String formatOutboxTextForDws(JsonNode payload) {
        if (payload.hasNonNull("digest_id") || payload.hasNonNull("session_id")) {
            return formatDigestMessage(
                    firstNonBlank(textField(payload, "title"), "Waker Proactive Briefing"),
                    firstNonBlank(textField(payload, "employee_id"), "general-assistant"),
                    firstNonBlank(textField(payload, "urgency"), "normal"),
                    textField(payload, "summary_markdown"),
                    textField(payload, "digest_id"),
                    textField(payload, "session_id"));
        }
        return formatScheduledTaskMessage(payload);
    }

    private static String formatScheduledTaskMessage(JsonNode payload) {
        String taskName = textField(payload, "task_name");
        String status = textField(payload, "status");
        String summary = textField(payload, "summary");
        String error = textField(payload, "error");

        StringBuilder md = new StringBuilder();
        md.append("⏰ **Waker 定时任务通知: ")
                .append(taskName.isEmpty() ? "Scheduled Task" : taskName)
                .append("**\n");
        if (!status.isEmpty()) {
            md.append("- 状态: `").append(status).append("`\n");
        }
        if (!summary.isEmpty()) {
            md.append("\n").append(summary);
        }
        if (!error.isEmpty()) {
            md.append("\n- 错误: ").append(error);
        }
        return md.toString();
    }

    static String formatDigestMessage(
            String title,
            String employeeId,
            String urgency,
            String summaryMarkdown,
            String digestId,
            String sessionId) {
        StringBuilder sb = new StringBuilder();
        sb.append("**[Waker 主动简报] ").append(title).append("**\n");
        sb.append("- **负责员工**: `")
                .append(employeeId)
                .append("` | **紧急度**: `")
                .append(urgency)
                .append("`\n\n");
        if (summaryMarkdown != null && !summaryMarkdown.isBlank()) {
            sb.append(summaryMarkdown.trim()).append("\n\n");
        }
        sb.append("---\n");
        sb.append("> 直接回复此消息即可唤醒 **").append(employeeId).append("** 继续当前上下文对话");
        if (digestId != null && !digestId.isBlank()) {
            sb.append(" `[digest:").append(digestId).append("]`");
        } else if (sessionId != null && !sessionId.isBlank()) {
            sb.append(" `[session:").append(sessionId).append("]`");
        }
        return sb.toString();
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

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(json, MAP_TYPE);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractNestedMap(Object obj) {
        if (obj instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                if (k != null) {
                    copy.put(k.toString(), v);
                }
            });
            return copy;
        }
        return new LinkedHashMap<>();
    }

    private static String stringObj(Object v) {
        return v == null ? "" : v.toString().trim();
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        return b == null ? "" : b.trim();
    }
}
