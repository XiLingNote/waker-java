package com.waker.server.channel.policy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Consumes pending IM entries from {@link NotificationOutboxRepository}, delivers proactive briefings to the user's
 * connected DingTalk/WeChat targets via {@link ChannelService}, updates {@link ChannelThreadBindingRepository} and
 * {@link ProactiveSessionTracker} so subsequent user replies wake up the exact S09 {@code sessionId}, and updates
 * delivery status in {@link ProactiveDigestRepository}.
 */
public final class ProactiveImDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ProactiveImDispatcher.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public record DispatchResult(int processedCount, int sentCount, int failedCount, int skippedCount) {}

    private record DeliveryTarget(
            String externalChatId, String externalUserId, String sessionWebhook, String contextToken) {}

    private final NotificationOutboxRepository outboxRepository;
    private final ProactiveDigestRepository digestRepository;
    private final ChannelConnectionRepository connectionRepository;
    private final ChannelThreadBindingRepository threadBindingRepository;
    private final ThreadMetaRepository threadMetaRepository;
    private final ChannelService channelService;
    private final ProactiveSessionTracker sessionTracker;
    private final Clock clock;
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
    }

    public DispatchResult dispatchPendingOutbox(int limit) {
        if (!dispatchLock.tryLock()) {
            return new DispatchResult(0, 0, 0, 0);
        }
        try {
            List<NotificationOutboxRecord> pending = outboxRepository.listPending(limit);
            int processed = 0;
            int sent = 0;
            int failed = 0;
            int skipped = 0;

            for (NotificationOutboxRecord entry : pending) {
                String channel = entry.channelType() == null
                        ? ""
                        : entry.channelType().trim().toLowerCase(Locale.ROOT);
                Optional<ChannelAdapter> adapterOpt = channelService.findAdapter(channel);
                if (adapterOpt.isEmpty()) {
                    skipped++;
                    continue;
                }
                if (!adapterOpt.get().isRunning()) {
                    skipped++;
                    continue;
                }
                processed++;
                try {
                    boolean delivered = dispatchOutboxEntry(entry, channel);
                    if (delivered) {
                        outboxRepository.markSent(entry.id());
                        sent++;
                    } else {
                        outboxRepository.markFailed(
                                entry.id(),
                                "No connected IM target found for userId=" + entry.userId() + ", channel=" + channel);
                        failed++;
                    }
                } catch (Exception ex) {
                    String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                    outboxRepository.markFailed(entry.id(), msg);
                    failed++;
                    log.warn("Failed to dispatch IM outbox id={} channel={}: {}", entry.id(), channel, msg);
                }
            }
            return new DispatchResult(processed, sent, failed, skipped);
        } finally {
            dispatchLock.unlock();
        }
    }

    /**
     * Dispatches a specific {@link ProactiveDigestRecord} directly to the user's connected IM target
     * (used by manual trigger APIs or tests).
     */
    public boolean dispatchDigest(ProactiveDigestRecord digest) {
        Objects.requireNonNull(digest, "digest must not be null");
        String channel = digest.deliveryChannel() == null
                ? ""
                : digest.deliveryChannel().trim().toLowerCase(Locale.ROOT);
        Optional<ChannelAdapter> adapterOpt = channelService.findAdapter(channel);
        if (adapterOpt.isEmpty() || !adapterOpt.get().isRunning()) {
            return false;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("digest_id", digest.id());
        payload.put("session_id", digest.sessionId());
        payload.put("project_id", digest.projectId());
        payload.put("employee_id", digest.employeeId());
        payload.put("title", digest.title());
        payload.put("urgency", digest.urgency());
        payload.put("summary_markdown", digest.summaryMarkdown());
        return deliverDigestPayload(digest.userId(), channel, JsonUtils.readTree(JsonUtils.toJson(payload)));
    }

    private boolean dispatchOutboxEntry(NotificationOutboxRecord entry, String channel) {
        JsonNode payload = parseJsonSafe(entry.payloadJson());
        if (payload.hasNonNull("digest_id") || payload.hasNonNull("session_id")) {
            return deliverDigestPayload(entry.userId(), channel, payload);
        }
        return deliverScheduledTaskPayload(entry.userId(), channel, payload);
    }

    private boolean deliverDigestPayload(String userId, String channel, JsonNode payload) {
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
        String explicitChatId = textField(payload, "external_chat_id");

        Optional<DeliveryTarget> targetOpt = resolveDeliveryTarget(userId, channel, explicitChatId);
        if (targetOpt.isEmpty()) {
            return false;
        }
        DeliveryTarget target = targetOpt.get();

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

        ChannelThreadBindingRecord binding =
                bindProactiveSessionToChat(userId, channel, target, sessionId, employeeId, digestId, title);

        OutboundMessage outbound = new OutboundMessage(
                channel,
                target.externalChatId(),
                target.externalUserId(),
                null,
                formattedText,
                binding == null ? null : binding.threadId(),
                List.of(),
                outboundMeta);

        String outboundMessageId = channelService.sendDirectWithReceipt(outbound);
        if (!sessionId.isEmpty()) {
            sessionTracker.recordOutbound(
                    channel, outboundMessageId, userId, target.externalChatId(), sessionId, employeeId, digestId);
        }
        if (!digestId.isEmpty()) {
            digestRepository.updateDeliveryStatus(digestId, "delivered", clock.instant());
        }
        log.info(
                "Dispatched proactive digest to IM channel={} userId={} chatId={} sessionId={} employeeId={}",
                channel,
                userId,
                target.externalChatId(),
                sessionId,
                employeeId);
        return true;
    }

    private boolean deliverScheduledTaskPayload(String userId, String channel, JsonNode payload) {
        Optional<DeliveryTarget> targetOpt =
                resolveDeliveryTarget(userId, channel, textField(payload, "external_chat_id"));
        if (targetOpt.isEmpty()) {
            return false;
        }
        DeliveryTarget target = targetOpt.get();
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

        Map<String, Object> outboundMeta = new LinkedHashMap<>();
        outboundMeta.put("title", taskName.isEmpty() ? "Waker Scheduled Task" : taskName);
        if (target.sessionWebhook() != null && !target.sessionWebhook().isBlank()) {
            outboundMeta.put("session_webhook", target.sessionWebhook());
        }
        if (target.contextToken() != null && !target.contextToken().isBlank()) {
            outboundMeta.put("context_token", target.contextToken());
        }

        channelService.sendDirectWithReceipt(new OutboundMessage(
                channel,
                target.externalChatId(),
                target.externalUserId(),
                null,
                md.toString(),
                null,
                List.of(),
                outboundMeta));
        return true;
    }

    private Optional<DeliveryTarget> resolveDeliveryTarget(String userId, String channel, String explicitChatId) {
        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        List<ChannelConnectionRecord> connections =
                connectionRepository.listConnectedByOwnerAndProvider(userId, channel);
        if (connections.isEmpty()) {
            return Optional.empty();
        }
        ChannelConnectionRecord primaryConn = connections.get(0);
        Map<String, Object> connMeta = parseMap(primaryConn.metadataJson());
        String preferredGroupName = stringObj(connMeta.get("notification_group_name"));

        List<ChannelThreadBindingRecord> userBindings = threadBindingRepository.listByUser(userId).stream()
                .filter(b -> channel.equalsIgnoreCase(b.channelType()))
                .toList();

        ChannelThreadBindingRecord matchedBinding = null;
        if (explicitChatId != null && !explicitChatId.isBlank()) {
            matchedBinding = userBindings.stream()
                    .filter(b -> explicitChatId.equals(b.externalChatId()))
                    .findFirst()
                    .orElse(null);
        }
        if (matchedBinding == null && !preferredGroupName.isEmpty()) {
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
            return Optional.of(new DeliveryTarget(
                    matchedBinding.externalChatId(), matchedBinding.externalUserId(), webhook, ctxToken));
        }

        // Fallback when user has an active connection but no chat binding yet (e.g., direct WeChat DM)
        String fallbackChatId = firstNonBlank(
                explicitChatId,
                firstNonBlank(stringObj(connMeta.get("last_chat_id")), primaryConn.externalAccountId()));
        if (fallbackChatId.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new DeliveryTarget(
                fallbackChatId,
                primaryConn.externalAccountId(),
                stringObj(connMeta.get("session_webhook")),
                stringObj(connMeta.get("context_token"))));
    }

    private ChannelThreadBindingRecord bindProactiveSessionToChat(
            String userId,
            String channel,
            DeliveryTarget target,
            String sessionId,
            String employeeId,
            String digestId,
            String title) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        Optional<ChannelThreadBindingRecord> existingOpt = threadBindingRepository.findByChannelAndExternal(
                channel, target.externalChatId(), target.externalUserId());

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
                target.externalChatId(),
                target.externalUserId(),
                threadId,
                sessionId,
                employeeId,
                JsonUtils.toJson(meta));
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
