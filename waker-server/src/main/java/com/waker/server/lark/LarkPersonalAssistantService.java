package com.waker.server.lark;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.lark.LarkAutoReplyLogRecord;
import com.waker.storage.lark.LarkAutoReplyLogRepository;
import com.waker.storage.lark.LarkAutoReplySettingsRecord;
import com.waker.storage.lark.LarkAutoReplySettingsRepository;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

/**
 * Manages per-employee Feishu/Lark personal message polling ({@code lark-cli im +chat-messages-list --as user})
 * and AI draft-approval / whitelist-auto / full-auto reply workflows
 * ({@code lark-cli im +messages-reply --as user} / {@code +messages-send --as user}).
 */
public final class LarkPersonalAssistantService implements AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(LarkPersonalAssistantService.class);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_SEEN_IDS_PER_CHAT = 1000;

    @FunctionalInterface
    public interface ReplyGenerator {
        String generate(
                String userId,
                LarkAutoReplySettingsRecord settings,
                DigitalEmployeeProfile employee,
                IncomingLarkMessage message);
    }

    public record IncomingLarkMessage(
            String messageId,
            String chatId,
            String senderOpenId,
            String senderName,
            String senderType,
            boolean fromSelf,
            String content,
            long createTimeMillis) {}

    public record RuntimeState(
            boolean running,
            String state,
            List<String> watchedChats,
            int pollIntervalSeconds,
            Instant lastPollAt,
            String lastError) {}

    public record ChatSummary(String chatId, String name, String chatMode, String description) {}

    public record ChatListResult(List<ChatSummary> chats, String notice) {}

    private final LarkAutoReplySettingsRepository settingsRepo;
    private final LarkAutoReplyLogRepository logRepo;
    private final LarkCliExecutor cliExecutor;
    private final LarkAuthManager authManager;
    private final DigitalEmployeeRegistry employeeRegistry;
    private final ReplyGenerator replyGenerator;
    private final Clock clock;

    private final ConcurrentHashMap<String, UserPoller> pollers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, ChatCursor>> cursorsByUser =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> selfOpenIdByUser = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Instant>> cooldownByUser =
            new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public LarkPersonalAssistantService(
            LarkAutoReplySettingsRepository settingsRepo,
            LarkAutoReplyLogRepository logRepo,
            LarkCliExecutor cliExecutor,
            LarkAuthManager authManager,
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            String defaultModelName) {
        this(
                settingsRepo,
                logRepo,
                cliExecutor,
                authManager,
                employeeRegistry,
                defaultLlmReplyGenerator(modelFactory, defaultModelName),
                Clock.systemUTC());
    }

    public LarkPersonalAssistantService(
            LarkAutoReplySettingsRepository settingsRepo,
            LarkAutoReplyLogRepository logRepo,
            LarkCliExecutor cliExecutor,
            LarkAuthManager authManager,
            DigitalEmployeeRegistry employeeRegistry,
            ReplyGenerator replyGenerator,
            Clock clock) {
        this.settingsRepo = Objects.requireNonNull(settingsRepo, "settingsRepo must not be null");
        this.logRepo = Objects.requireNonNull(logRepo, "logRepo must not be null");
        this.cliExecutor = Objects.requireNonNull(cliExecutor, "cliExecutor must not be null");
        this.authManager = authManager;
        this.employeeRegistry = employeeRegistry;
        this.replyGenerator = Objects.requireNonNull(replyGenerator, "replyGenerator must not be null");
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public LarkAutoReplySettingsRecord getSettings(String userId) {
        return settingsRepo.findByUser(userId).orElseGet(() -> LarkAutoReplySettingsRecord.defaults(userId));
    }

    public LarkAutoReplySettingsRecord updateSettings(String userId, LarkAutoReplySettingsRecord next) {
        LarkAutoReplySettingsRecord saved = settingsRepo.save(next);
        syncPoller(userId, saved);
        return saved;
    }

    public List<LarkAutoReplyLogRecord> listLogs(String userId, String status, String query, int limit) {
        return logRepo.listRecentByUser(userId, status, query, limit);
    }

    public long countPendingDrafts(String userId) {
        return logRepo.countByUserAndStatus(userId, LarkAutoReplyLogRecord.STATUS_DRAFT);
    }

    public RuntimeState getRuntimeState(String userId) {
        UserPoller poller = pollers.get(userId);
        if (poller == null) {
            LarkAutoReplySettingsRecord settings = getSettings(userId);
            return new RuntimeState(
                    false, "stopped", settings.watchChatIdList(), settings.pollIntervalSeconds(), null, "");
        }
        return poller.snapshot();
    }

    public RuntimeState startForUser(String userId) {
        LarkAutoReplySettingsRecord current = getSettings(userId);
        if (!current.enabled()) {
            current = settingsRepo.save(new LarkAutoReplySettingsRecord(
                    userId,
                    true,
                    current.mode(),
                    current.employeeId(),
                    current.watchChatIds(),
                    current.pollIntervalSeconds(),
                    current.allowedChatIds(),
                    current.allowedSenderIds(),
                    current.excludedSenders(),
                    current.customPrompt(),
                    current.replySuffix(),
                    current.maxDailyReplies(),
                    current.conversationCooldownSeconds(),
                    current.version(),
                    current.createdAt(),
                    clock.instant()));
        }
        syncPoller(userId, current);
        return getRuntimeState(userId);
    }

    public RuntimeState stopForUser(String userId) {
        UserPoller poller = pollers.remove(userId);
        if (poller != null) {
            poller.stop();
        }
        LarkAutoReplySettingsRecord current = getSettings(userId);
        if (current.enabled()) {
            settingsRepo.save(new LarkAutoReplySettingsRecord(
                    userId,
                    false,
                    current.mode(),
                    current.employeeId(),
                    current.watchChatIds(),
                    current.pollIntervalSeconds(),
                    current.allowedChatIds(),
                    current.allowedSenderIds(),
                    current.excludedSenders(),
                    current.customPrompt(),
                    current.replySuffix(),
                    current.maxDailyReplies(),
                    current.conversationCooldownSeconds(),
                    current.version(),
                    current.createdAt(),
                    clock.instant()));
        }
        return getRuntimeState(userId);
    }

    public void stopPollerOnly(String userId) {
        UserPoller poller = pollers.remove(userId);
        if (poller != null) {
            poller.stop();
        }
    }

    /** Resumes polling for all persisted enabled users after service startup when {@code lark-cli} is present. */
    public void resumeEnabledAssistants() {
        if (closed.get() || !cliExecutor.detectBinaryInstalled()) {
            return;
        }
        for (LarkAutoReplySettingsRecord settings : settingsRepo.listEnabled()) {
            if (settings.enabled() && !settings.watchChatIdList().isEmpty()) {
                syncPoller(settings.userId(), settings);
            }
        }
    }

    /** Seeds a known self open_id for the user (useful in tests or after auth status refresh). */
    public void registerSelfOpenId(String userId, String selfOpenId) {
        if (userId != null && selfOpenId != null && !selfOpenId.isBlank()) {
            selfOpenIdByUser.put(userId, selfOpenId.trim());
        }
    }

    /** Polls all configured {@code watchChatIds} once for {@code userId} and returns newly handled log records. */
    public List<LarkAutoReplyLogRecord> pollOnceForUser(String userId) {
        LarkAutoReplySettingsRecord settings = getSettings(userId);
        if (!settings.enabled()) {
            return List.of();
        }
        List<String> chats = settings.watchChatIdList();
        if (chats.isEmpty()) {
            return List.of();
        }
        ensureSelfOpenIdResolved(userId);
        List<LarkAutoReplyLogRecord> results = new ArrayList<>();
        for (String chatId : chats) {
            LarkCliExecutor.CommandOutcome outcome = cliExecutor.runCommand(
                    userId, List.of("im", "+chat-messages-list", "--as", "user", "--chat-id", chatId), COMMAND_TIMEOUT);
            if (!outcome.isSuccess()) {
                log.debug(
                        "lark-cli +chat-messages-list failed for userId={} chatId={}: {}",
                        userId,
                        chatId,
                        sanitizeError(outcome));
                continue;
            }
            List<IncomingLarkMessage> messages = parseChatMessagesOutput(chatId, outcome.stdout());
            results.addAll(processPolledMessages(userId, chatId, messages, settings));
        }
        return results;
    }

    List<LarkAutoReplyLogRecord> processPolledMessages(
            String userId, String chatId, List<IncomingLarkMessage> messages, LarkAutoReplySettingsRecord settings) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        ChatCursor cursor = cursorsByUser
                .computeIfAbsent(userId, ignored -> new ConcurrentHashMap<>())
                .computeIfAbsent(chatId, ignored -> new ChatCursor(0L));

        List<IncomingLarkMessage> sorted = messages.stream()
                .sorted(Comparator.comparingLong(IncomingLarkMessage::createTimeMillis))
                .toList();

        List<LarkAutoReplyLogRecord> handled = new ArrayList<>();
        for (IncomingLarkMessage msg : sorted) {
            if (!cursor.tryAccept(msg.messageId(), msg.createTimeMillis())) {
                continue;
            }
            handleIncomingMessage(userId, msg, settings).ifPresent(handled::add);
        }
        return handled;
    }

    public Optional<LarkAutoReplyLogRecord> handleIncomingMessage(
            String userId, IncomingLarkMessage message, LarkAutoReplySettingsRecord settings) {
        if (message == null || message.content().isBlank()) {
            return Optional.empty();
        }
        if (settings == null || !settings.enabled()) {
            return Optional.empty();
        }
        // Skip messages sent by self or bot/app to prevent self-reply loops
        if (isSelfMessage(userId, message)) {
            return Optional.empty();
        }

        Instant now = clock.instant();
        String logId = "lrkr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        String eventKey = !message.messageId().isBlank()
                ? message.messageId()
                : message.chatId() + ":" + message.senderOpenId() + ":" + message.createTimeMillis() + ":"
                        + message.content().hashCode();

        // 1. Excluded sender guardrail
        if (isExcludedSender(settings.excludedSenders(), message.senderName(), message.senderOpenId())) {
            LarkAutoReplyLogRecord skipped = new LarkAutoReplyLogRecord(
                    logId,
                    userId,
                    eventKey,
                    message.chatId(),
                    message.messageId(),
                    message.senderOpenId(),
                    message.senderName(),
                    truncate(message.content(), 2000),
                    "",
                    LarkAutoReplyLogRecord.STATUS_SKIPPED,
                    "发件人在免打扰名单中",
                    now,
                    now);
            return logRepo.createIfAbsent(skipped) ? Optional.of(skipped) : Optional.empty();
        }

        // 2. Atomic event deduplication before invoking LLM
        LarkAutoReplyLogRecord placeholder = new LarkAutoReplyLogRecord(
                logId,
                userId,
                eventKey,
                message.chatId(),
                message.messageId(),
                message.senderOpenId(),
                message.senderName(),
                truncate(message.content(), 2000),
                "",
                LarkAutoReplyLogRecord.STATUS_SENDING,
                "正在生成飞书回复...",
                now,
                now);
        if (!logRepo.createIfAbsent(placeholder)) {
            return Optional.empty();
        }

        // 3. Daily reply quota & conversation cooldown guardrail
        Instant startOfDay = now.atZone(ZoneOffset.UTC)
                .toLocalDate()
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant();
        long sentToday = logRepo.countSentSince(userId, startOfDay);
        if (sentToday >= settings.maxDailyReplies()) {
            logRepo.transition(
                    logId,
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_SKIPPED,
                    "",
                    "已达到每日回复上限（" + settings.maxDailyReplies() + " 条/天）",
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        String cooldownReason =
                checkAndRecordCooldown(userId, message.chatId(), settings.conversationCooldownSeconds(), now);
        if (cooldownReason != null) {
            logRepo.transition(
                    logId,
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_SKIPPED,
                    "",
                    cooldownReason,
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        // 4. Generate reply using bound digital employee + customPrompt
        DigitalEmployeeProfile employee = resolveEmployee(settings.employeeId());
        String generated;
        try {
            generated = replyGenerator.generate(userId, settings, employee, message);
        } catch (Exception ex) {
            log.warn("Failed to generate Lark auto-reply for userId={}: {}", userId, ex.getMessage());
            logRepo.transition(
                    logId,
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_FAILED,
                    "",
                    "AI 生成回复失败: " + ex.getClass().getSimpleName(),
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        String trimmedReply = generated == null ? "" : generated.trim();
        if (trimmedReply.isEmpty() || "[SKIP]".equalsIgnoreCase(trimmedReply)) {
            logRepo.transition(
                    logId,
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_SKIPPED,
                    "",
                    "模型判断该消息无需回复",
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        String finalReply = applyReplySuffix(trimmedReply, settings.replySuffix());

        // 5. Three-tier policy: draft_approval | whitelist_auto | full_auto
        boolean shouldAutoSend = shouldAutoSend(settings, message);
        if (!shouldAutoSend) {
            String draftReason = settings.isWhitelistAuto() ? "未命中白名单，已生成回复草稿等待人工确认" : "已生成回复草稿，等待本人确认发送";
            logRepo.transition(
                    logId,
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_DRAFT,
                    finalReply,
                    draftReason,
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        LarkCliExecutor.CommandOutcome outcome =
                sendReplyViaLark(userId, message.chatId(), message.messageId(), finalReply);
        if (outcome.isSuccess()) {
            String sentReason = settings.isWhitelistAuto() ? "命中白名单，已通过个人飞书自动回复" : "已通过个人飞书自动回复";
            logRepo.transition(
                    logId,
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_SENT,
                    finalReply,
                    sentReason,
                    clock.instant());
        } else {
            logRepo.transition(
                    logId,
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_FAILED,
                    finalReply,
                    sanitizeError(outcome),
                    clock.instant());
        }
        return logRepo.findByIdAndUser(logId, userId);
    }

    public LarkAutoReplyLogRecord sendDraft(String userId, String logId, String editedReply) {
        LarkAutoReplyLogRecord existing = logRepo.findByIdAndUser(logId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "未找到对应的飞书回复记录: " + logId));
        if (!LarkAutoReplyLogRecord.STATUS_DRAFT.equals(existing.status())) {
            throw new WakerException(ErrorCode.CONFLICT, "当前记录状态为 " + existing.status() + "，仅草稿状态支持发送");
        }
        String finalText = (editedReply != null && !editedReply.isBlank())
                ? editedReply.trim()
                : existing.replyText().trim();
        if (finalText.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "回复内容不能为空");
        }

        Instant now = clock.instant();
        int claimed = logRepo.transition(
                existing.id(),
                userId,
                LarkAutoReplyLogRecord.STATUS_DRAFT,
                LarkAutoReplyLogRecord.STATUS_SENDING,
                finalText,
                "正在通过 lark-cli 发送...",
                now);
        if (claimed == 0) {
            throw new WakerException(ErrorCode.CONFLICT, "该草稿已被处理或正在发送中");
        }

        LarkCliExecutor.CommandOutcome outcome =
                sendReplyViaLark(userId, existing.chatId(), existing.messageId(), finalText);
        Instant doneAt = clock.instant();
        if (outcome.isSuccess()) {
            logRepo.transition(
                    existing.id(),
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_SENT,
                    finalText,
                    "已人工确认并通过个人飞书发送",
                    doneAt);
        } else {
            logRepo.transition(
                    existing.id(),
                    userId,
                    LarkAutoReplyLogRecord.STATUS_SENDING,
                    LarkAutoReplyLogRecord.STATUS_FAILED,
                    finalText,
                    sanitizeError(outcome),
                    doneAt);
        }
        return logRepo.findByIdAndUser(existing.id(), userId).orElseThrow();
    }

    public LarkAutoReplyLogRecord discardDraft(String userId, String logId) {
        LarkAutoReplyLogRecord existing = logRepo.findByIdAndUser(logId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "未找到对应的飞书回复记录: " + logId));
        int updated = logRepo.transition(
                existing.id(),
                userId,
                LarkAutoReplyLogRecord.STATUS_DRAFT,
                LarkAutoReplyLogRecord.STATUS_DISCARDED,
                null,
                "已人工丢弃草稿",
                clock.instant());
        if (updated == 0) {
            throw new WakerException(ErrorCode.CONFLICT, "当前记录状态为 " + existing.status() + "，无法丢弃");
        }
        return logRepo.findByIdAndUser(existing.id(), userId).orElseThrow();
    }

    public ChatListResult listChats(String userId, String query) {
        if (!cliExecutor.detectBinaryInstalled()) {
            return new ChatListResult(List.of(), "未检测到 lark-cli，请手动填写会话 ID（oc_xxx）");
        }
        String trimmedQuery = query == null ? "" : query.trim();
        boolean isSearch = !trimmedQuery.isEmpty();
        try {
            List<String> args = buildListChatsArgs(trimmedQuery, true);
            LarkCliExecutor.CommandOutcome outcome = cliExecutor.runCommand(userId, args, Duration.ofSeconds(15));
            // Fallback for older lark-cli versions that do not support --types on +chat-list
            if (!isSearch && !outcome.isSuccess() && isUnknownTypesFlagError(outcome)) {
                args = buildListChatsArgs(trimmedQuery, false);
                outcome = cliExecutor.runCommand(userId, args, Duration.ofSeconds(15));
            }
            if (!outcome.isSuccess()) {
                String detail = extractCliErrorDetail(outcome);
                log.warn(
                        "Failed to list Lark chats for userId={} cmd={}: {}",
                        userId,
                        args.size() > 1 ? args.get(1) : "im",
                        detail);
                return new ChatListResult(List.of(), buildChatListErrorNotice(detail));
            }
            Optional<String> jsonError = extractJsonFailureMessage(outcome.stdout());
            if (jsonError.isPresent()) {
                log.warn("Lark chat list returned error payload for userId={}: {}", userId, jsonError.get());
                return new ChatListResult(List.of(), buildChatListErrorNotice(jsonError.get()));
            }
            List<ChatSummary> chats = parseChatsOutput(outcome.stdout());
            return new ChatListResult(chats, chats.isEmpty() ? "未查询到匹配会话，可手动填写会话 ID（oc_xxx）" : "");
        } catch (Exception ex) {
            log.warn("Failed to list Lark chats for userId={}: {}", userId, ex.getMessage());
            return new ChatListResult(List.of(), "拉取会话列表失败，可手动填写会话 ID（oc_xxx）");
        }
    }

    private static List<String> buildListChatsArgs(String trimmedQuery, boolean includeTypes) {
        List<String> args = new ArrayList<>();
        args.add("im");
        if (!trimmedQuery.isEmpty()) {
            args.add("+chat-search");
            args.add("--as");
            args.add("user");
            args.add("--query");
            args.add(trimmedQuery);
            args.add("--page-size");
            args.add("50");
            args.add("--json");
        } else {
            args.add("+chat-list");
            args.add("--as");
            args.add("user");
            if (includeTypes) {
                args.add("--types");
                args.add("p2p,group");
            }
            args.add("--sort");
            args.add("active_time");
            args.add("--page-size");
            args.add("50");
            args.add("--json");
        }
        return args;
    }

    private static boolean isUnknownTypesFlagError(LarkCliExecutor.CommandOutcome outcome) {
        String combined = ((outcome.stderr() == null ? "" : outcome.stderr())
                        + "\n"
                        + (outcome.stdout() == null ? "" : outcome.stdout()))
                .toLowerCase(Locale.ROOT);
        return combined.contains("unknown flag") && combined.contains("--types");
    }

    private static String extractCliErrorDetail(LarkCliExecutor.CommandOutcome outcome) {
        if (outcome.timedOut()) {
            return "lark-cli 命令执行超时";
        }
        String combined = ((outcome.stderr() == null ? "" : outcome.stderr())
                        + "\n"
                        + (outcome.stdout() == null ? "" : outcome.stdout()))
                .trim();
        Optional<String> hint = LarkAuthManager.extractErrorHintFromOutput(combined);
        if (hint.isPresent() && !hint.get().isBlank()) {
            return truncate(hint.get().trim(), 200);
        }
        return sanitizeError(outcome);
    }

    private static Optional<String> extractJsonFailureMessage(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = JsonUtils.mapper().readTree(stdout.trim());
            if (root != null && root.isObject()) {
                JsonNode okNode = root.get("ok");
                JsonNode codeNode = root.get("code");
                boolean failed = (okNode != null && okNode.isBoolean() && !okNode.asBoolean())
                        || (codeNode != null && codeNode.isNumber() && codeNode.asInt() != 0);
                if (failed) {
                    Optional<String> hint = LarkAuthManager.extractErrorHintFromOutput(stdout);
                    if (hint.isPresent() && !hint.get().isBlank()) {
                        return hint;
                    }
                    String msg = firstText(root, "msg", "message");
                    return Optional.of(msg.isEmpty() ? "飞书接口返回失败" : msg);
                }
            }
        } catch (Exception ignored) {
            // Non-JSON payload handled downstream
        }
        return Optional.empty();
    }

    private static String buildChatListErrorNotice(String detail) {
        String lower = detail == null ? "" : detail.toLowerCase(Locale.ROOT);
        if (lower.contains("99991679")
                || lower.contains("99991672")
                || lower.contains("im:chat:read")
                || lower.contains("scope")
                || lower.contains("permission")
                || lower.contains("forbidden")) {
            return "飞书账号缺少会话读取权限（im:chat:read），请在飞书开放平台开通后重新授权登录；也可手动填写会话 ID（oc_xxx）";
        }
        if (lower.contains("not logged in")
                || lower.contains("unauthenticated")
                || lower.contains("unauthorized")
                || lower.contains("token")
                || lower.contains("auth login")) {
            return "当前个人飞书未登录或授权已过期，请先重新授权登录；也可手动填写会话 ID（oc_xxx）";
        }
        if (detail != null && !detail.isBlank()) {
            return "无法自动拉取飞书会话列表（" + truncate(detail, 120) + "），可手动填写会话 ID（oc_xxx）";
        }
        return "无法自动拉取飞书会话列表，可手动填写会话 ID（oc_xxx）";
    }

    LarkCliExecutor.CommandOutcome sendReplyViaLark(String userId, String chatId, String messageId, String replyText) {
        List<String> args = new ArrayList<>();
        args.add("im");
        if (messageId != null && !messageId.isBlank()) {
            args.add("+messages-reply");
            args.add("--as");
            args.add("user");
            args.add("--message-id");
            args.add(messageId.trim());
            args.add("--text");
            args.add(replyText);
        } else if (chatId != null && !chatId.isBlank()) {
            args.add("+messages-send");
            args.add("--as");
            args.add("user");
            args.add("--chat-id");
            args.add(chatId.trim());
            args.add("--text");
            args.add(replyText);
        } else {
            return new LarkCliExecutor.CommandOutcome(1, "", "缺少有效的飞书消息 ID 或会话 ID", false);
        }
        return cliExecutor.runCommand(userId, args, COMMAND_TIMEOUT);
    }

    private void syncPoller(String userId, LarkAutoReplySettingsRecord settings) {
        if (closed.get() || settings == null || !settings.enabled()) {
            stopPollerOnly(userId);
            return;
        }
        List<String> chats = settings.watchChatIdList();
        if (!cliExecutor.detectBinaryInstalled()) {
            UserPoller poller = pollers.computeIfAbsent(userId, UserPoller::new);
            poller.markError(chats, settings.pollIntervalSeconds(), "未检测到 lark-cli 命令行工具，无法启动轮询");
            return;
        }
        if (chats.isEmpty()) {
            UserPoller poller = pollers.computeIfAbsent(userId, UserPoller::new);
            poller.markError(chats, settings.pollIntervalSeconds(), "请先配置至少一个监听会话 ID（watch_chat_ids）");
            return;
        }

        // Initialize baseline cursor to current time so first poll does not replay historical messages
        long baselineMillis = clock.instant().toEpochMilli();
        ConcurrentHashMap<String, ChatCursor> userCursors =
                cursorsByUser.computeIfAbsent(userId, ignored -> new ConcurrentHashMap<>());
        for (String chatId : chats) {
            userCursors.putIfAbsent(chatId, new ChatCursor(baselineMillis));
        }

        UserPoller poller = pollers.computeIfAbsent(userId, UserPoller::new);
        poller.startOrUpdate(chats, settings.pollIntervalSeconds(), () -> runPollLoop(userId, poller));
    }

    private void runPollLoop(String userId, UserPoller poller) {
        while (!closed.get() && !poller.isStopped()) {
            try {
                pollOnceForUser(userId);
                poller.markPolled(clock.instant(), "");
            } catch (Exception ex) {
                log.warn("Error in Lark poll loop for userId={}: {}", userId, ex.getMessage());
                poller.markPolled(clock.instant(), "轮询异常: " + truncate(ex.getMessage(), 160));
            }
            int intervalSec = poller.pollIntervalSeconds();
            try {
                Thread.sleep(Math.max(LarkAutoReplySettingsRecord.MIN_POLL_INTERVAL_SECONDS, intervalSec) * 1000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void ensureSelfOpenIdResolved(String userId) {
        if (selfOpenIdByUser.containsKey(userId) || authManager == null) {
            return;
        }
        try {
            LarkAuthManager.AuthStatusSnapshot status = authManager.queryAuthStatus(userId);
            if (status != null
                    && status.userOpenId() != null
                    && !status.userOpenId().isBlank()) {
                selfOpenIdByUser.put(userId, status.userOpenId().trim());
            }
        } catch (Exception ex) {
            log.debug("Failed to resolve self open_id for userId={}: {}", userId, ex.getMessage());
        }
    }

    private boolean isSelfMessage(String userId, IncomingLarkMessage msg) {
        if (msg.fromSelf()) {
            return true;
        }
        if ("app".equalsIgnoreCase(msg.senderType()) || "bot".equalsIgnoreCase(msg.senderType())) {
            return true;
        }
        String selfOpenId = selfOpenIdByUser.get(userId);
        if (selfOpenId != null
                && !selfOpenId.isBlank()
                && !msg.senderOpenId().isBlank()
                && selfOpenId.equalsIgnoreCase(msg.senderOpenId().trim())) {
            return true;
        }
        return false;
    }

    private static boolean shouldAutoSend(LarkAutoReplySettingsRecord settings, IncomingLarkMessage msg) {
        if (settings.isFullAuto()) {
            return true;
        }
        if (!settings.isWhitelistAuto()) {
            return false;
        }
        List<String> allowedChats = settings.allowedChatIdList();
        if (!msg.chatId().isBlank() && matchesAnyIgnoreCase(allowedChats, msg.chatId())) {
            return true;
        }
        List<String> allowedSenders = settings.allowedSenderIdList();
        if (!msg.senderOpenId().isBlank() && matchesAnyIgnoreCase(allowedSenders, msg.senderOpenId())) {
            return true;
        }
        return !msg.senderName().isBlank() && matchesAnyIgnoreCase(allowedSenders, msg.senderName());
    }

    private static boolean matchesAnyIgnoreCase(List<String> candidates, String target) {
        String norm = target.trim().toLowerCase(Locale.ROOT);
        for (String c : candidates) {
            if (c.trim().toLowerCase(Locale.ROOT).equals(norm)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExcludedSender(List<String> excluded, String senderName, String senderOpenId) {
        if (excluded == null || excluded.isEmpty()) {
            return false;
        }
        String lowerName = senderName == null ? "" : senderName.trim().toLowerCase(Locale.ROOT);
        String lowerId = senderOpenId == null ? "" : senderOpenId.trim().toLowerCase(Locale.ROOT);
        for (String entry : excluded) {
            String target = entry.trim().toLowerCase(Locale.ROOT);
            if (!target.isEmpty() && (target.equals(lowerName) || target.equals(lowerId))) {
                return true;
            }
        }
        return false;
    }

    private String checkAndRecordCooldown(String userId, String chatId, int cooldownSeconds, Instant now) {
        if (cooldownSeconds <= 0 || chatId == null || chatId.isBlank()) {
            return null;
        }
        ConcurrentHashMap<String, Instant> userMap =
                cooldownByUser.computeIfAbsent(userId, ignored -> new ConcurrentHashMap<>());
        AtomicReference<String> blockedReason = new AtomicReference<>();
        userMap.compute(chatId, (ignored, prev) -> {
            if (prev != null && Duration.between(prev, now).getSeconds() < cooldownSeconds) {
                blockedReason.set("会话冷却中（" + cooldownSeconds + " 秒内不重复回复）");
                return prev;
            }
            return now;
        });
        return blockedReason.get();
    }

    private static String applyReplySuffix(String reply, String suffix) {
        if (suffix == null || suffix.isBlank()) {
            return reply;
        }
        String trimmedSuffix = suffix.trim();
        if (reply.endsWith(trimmedSuffix)) {
            return reply;
        }
        return reply + "\n" + trimmedSuffix;
    }

    private DigitalEmployeeProfile resolveEmployee(String employeeId) {
        if (employeeRegistry == null) {
            return null;
        }
        if (employeeId != null && !employeeId.isBlank()) {
            Optional<DigitalEmployeeProfile> found = employeeRegistry.findById(employeeId.trim());
            if (found.isPresent()) {
                return found.get();
            }
        }
        return employeeRegistry.findById(employeeRegistry.defaultEmployeeId()).orElse(null);
    }

    static List<IncomingLarkMessage> parseChatMessagesOutput(String defaultChatId, String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JsonUtils.mapper().readTree(stdout.trim());
            JsonNode items = extractArrayNode(root, "items", "messages", "list");
            if (items == null || !items.isArray()) {
                return List.of();
            }
            List<IncomingLarkMessage> result = new ArrayList<>();
            for (JsonNode item : items) {
                if (item == null || !item.isObject()) {
                    continue;
                }
                String msgId = firstText(item, "message_id", "messageId", "id");
                String chatId = firstText(item, "chat_id", "chatId");
                if (chatId.isEmpty()) {
                    chatId = defaultChatId == null ? "" : defaultChatId;
                }
                JsonNode senderNode = item.get("sender");
                String senderOpenId = firstText(item, "sender_open_id", "senderOpenId", "sender_id");
                String senderName = firstText(item, "sender_name", "senderName");
                String senderType = firstText(item, "sender_type", "senderType");
                if (senderNode != null && senderNode.isObject()) {
                    if (senderOpenId.isEmpty()) {
                        senderOpenId = firstText(senderNode, "open_id", "id", "sender_id", "user_id");
                    }
                    if (senderName.isEmpty()) {
                        senderName = firstText(senderNode, "name", "display_name", "en_name");
                    }
                    if (senderType.isEmpty()) {
                        senderType = firstText(senderNode, "sender_type", "type");
                    }
                }
                if (senderName.isEmpty()) {
                    senderName = senderOpenId;
                }
                boolean fromSelf = item.path("is_self").asBoolean(false)
                        || item.path("from_self").asBoolean(false)
                        || item.path("isSelf").asBoolean(false);
                String content = extractMessageContent(item);
                if (content.isBlank()) {
                    continue;
                }
                long createTimeMillis = parseTimestampMillis(item);
                result.add(new IncomingLarkMessage(
                        msgId, chatId, senderOpenId, senderName, senderType, fromSelf, content, createTimeMillis));
            }
            return result;
        } catch (Exception ex) {
            return List.of();
        }
    }

    static List<ChatSummary> parseChatsOutput(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JsonUtils.mapper().readTree(stdout.trim());
            JsonNode items = extractArrayNode(root, "items", "chats", "list");
            if (items == null || !items.isArray()) {
                return List.of();
            }
            List<ChatSummary> result = new ArrayList<>();
            for (JsonNode item : items) {
                if (item == null || !item.isObject()) {
                    continue;
                }
                String chatId = firstText(item, "chat_id", "chatId", "id");
                if (chatId.isEmpty()) {
                    continue;
                }
                String name = firstText(item, "name", "title");
                String mode = firstText(item, "chat_mode", "chat_type", "type");
                String desc = firstText(item, "description");
                result.add(new ChatSummary(chatId, name.isEmpty() ? chatId : name, mode, desc));
            }
            return result;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static JsonNode extractArrayNode(JsonNode root, String... fieldNames) {
        if (root == null) {
            return null;
        }
        if (root.isArray()) {
            return root;
        }
        if (!root.isObject()) {
            return null;
        }
        for (String field : fieldNames) {
            JsonNode candidate = root.get(field);
            if (candidate != null && candidate.isArray()) {
                return candidate;
            }
        }
        JsonNode data = root.get("data");
        if (data != null) {
            if (data.isArray()) {
                return data;
            }
            if (data.isObject()) {
                for (String field : fieldNames) {
                    JsonNode candidate = data.get(field);
                    if (candidate != null && candidate.isArray()) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }

    private static String extractMessageContent(JsonNode item) {
        String raw = firstText(item, "text", "content");
        if (raw.isEmpty()) {
            JsonNode body = item.get("body");
            if (body != null && body.isObject()) {
                raw = firstText(body, "content", "text");
            }
        }
        if (raw.startsWith("{") && raw.endsWith("}")) {
            try {
                JsonNode parsed = JsonUtils.mapper().readTree(raw);
                String text = firstText(parsed, "text", "title");
                if (!text.isEmpty()) {
                    return text;
                }
            } catch (Exception ignored) {
                // Keep raw text
            }
        }
        return raw;
    }

    private static long parseTimestampMillis(JsonNode item) {
        for (String key : List.of("create_time", "createTime", "timestamp", "created_at")) {
            JsonNode node = item.get(key);
            if (node == null || node.isNull()) {
                continue;
            }
            if (node.isNumber()) {
                long v = node.asLong();
                return v > 0 && v < 10_000_000_000L ? v * 1000L : v;
            }
            if (node.isTextual()) {
                String text = node.asText().trim();
                if (text.isEmpty()) {
                    continue;
                }
                try {
                    long v = Long.parseLong(text);
                    return v > 0 && v < 10_000_000_000L ? v * 1000L : v;
                } catch (NumberFormatException ignored) {
                    try {
                        return Instant.parse(text).toEpochMilli();
                    } catch (Exception ignoredIso) {
                        // continue
                    }
                }
            }
        }
        return 0L;
    }

    private static ReplyGenerator defaultLlmReplyGenerator(WakerLlmModelFactory modelFactory, String defaultModelName) {
        return (userId, settings, employee, message) -> {
            if (modelFactory == null) {
                throw new IllegalStateException("WakerLlmModelFactory is unavailable");
            }
            String modelName = (employee != null
                            && employee.model() != null
                            && !employee.model().isBlank())
                    ? employee.model()
                    : defaultModelName;
            Model model = modelFactory.createModel(modelName);

            StringBuilder sys = new StringBuilder();
            sys.append("你正在作为员工本人的飞书个人助理代为起草/回复飞书消息。\n");
            sys.append("要求：\n");
            sys.append("1. 使用简体中文，语气自然、礼貌、简洁干练，直接给出回复正文，不要加任何“回复如下：”之类的前缀。\n");
            sys.append("2. 严禁虚构承诺、价格、排期或未核实的数据；拿不准的事项请礼貌说明稍后由本人确认。\n");
            sys.append("3. 如果对方发来的是无需回复的纯通知、表情、无意义刷屏或系统广播，请仅输出 [SKIP]。\n");
            if (employee != null
                    && employee.systemPrompt() != null
                    && !employee.systemPrompt().isBlank()) {
                sys.append("\n参考数字员工人设（")
                        .append(employee.name())
                        .append("）：\n")
                        .append(truncate(employee.systemPrompt(), 800))
                        .append("\n");
            }
            if (settings.customPrompt() != null && !settings.customPrompt().isBlank()) {
                sys.append("\n员工自定义回复指令：\n").append(settings.customPrompt()).append("\n");
            }

            StringBuilder userPrompt = new StringBuilder();
            userPrompt.append("会话 ID：").append(message.chatId()).append("\n");
            userPrompt.append("发送人：").append(message.senderName()).append("\n");
            userPrompt.append("对方消息内容：\n").append(truncate(message.content(), 1500));

            List<Msg> messages = List.of(
                    Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .textContent(sys.toString())
                            .build(),
                    Msg.builder()
                            .role(MsgRole.USER)
                            .textContent(userPrompt.toString())
                            .build());
            // Never set reasoning_effort for LiteLLM compatibility
            GenerateOptions options =
                    GenerateOptions.builder().temperature(0.3).maxTokens(512).build();
            List<ChatResponse> chunks = LlmPriorityContext.withPriority(
                    PriorityLlmLimiter.Priority.BACKGROUND, () -> model.stream(messages, List.of(), options)
                            .contextWrite(LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.BACKGROUND))
                            .collectList()
                            .block());
            return collectResponseText(chunks);
        };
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
        return sb.toString().trim();
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) {
            return "";
        }
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val != null && val.isTextual() && !val.asText().isBlank()) {
                return val.asText().trim();
            }
        }
        return "";
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    private static String sanitizeError(LarkCliExecutor.CommandOutcome outcome) {
        if (outcome.timedOut()) {
            return "lark-cli 命令执行超时";
        }
        String raw = (outcome.stderr() != null && !outcome.stderr().isBlank())
                ? outcome.stderr().trim()
                : (outcome.stdout() == null ? "" : outcome.stdout().trim());
        return raw.isEmpty() ? "lark-cli 执行失败（退出码 " + outcome.exitCode() + "）" : truncate(raw, 240);
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            for (UserPoller poller : List.copyOf(pollers.values())) {
                poller.stop();
            }
            pollers.clear();
        }
    }

    private static final class ChatCursor {
        private final ReentrantLock lock = new ReentrantLock();
        private long lastCreateTimeMillis;
        private final Set<String> seenMessageIds = new LinkedHashSet<>();

        ChatCursor(long initialCreateTimeMillis) {
            this.lastCreateTimeMillis = initialCreateTimeMillis;
        }

        boolean tryAccept(String messageId, long createTimeMillis) {
            lock.lock();
            try {
                if (messageId != null && !messageId.isBlank() && seenMessageIds.contains(messageId)) {
                    return false;
                }
                if (createTimeMillis > 0 && lastCreateTimeMillis > 0 && createTimeMillis < lastCreateTimeMillis) {
                    return false;
                }
                if (messageId != null && !messageId.isBlank()) {
                    seenMessageIds.add(messageId);
                    if (seenMessageIds.size() > MAX_SEEN_IDS_PER_CHAT) {
                        String oldest = seenMessageIds.iterator().next();
                        seenMessageIds.remove(oldest);
                    }
                }
                if (createTimeMillis > lastCreateTimeMillis) {
                    lastCreateTimeMillis = createTimeMillis;
                }
                return true;
            } finally {
                lock.unlock();
            }
        }
    }

    private static final class UserPoller {
        private final String userId;
        private final ReentrantLock lock = new ReentrantLock();
        private final AtomicBoolean stopped = new AtomicBoolean(true);
        private Thread workerThread;
        private List<String> watchedChats = List.of();
        private int pollIntervalSeconds = LarkAutoReplySettingsRecord.DEFAULT_POLL_INTERVAL_SECONDS;
        private Instant lastPollAt;
        private String state = "stopped";
        private String lastError = "";

        UserPoller(String userId) {
            this.userId = userId;
        }

        void startOrUpdate(List<String> chats, int intervalSec, Runnable loop) {
            lock.lock();
            try {
                List<String> nextChats = List.copyOf(chats);
                boolean configChanged = !this.watchedChats.equals(nextChats) || this.pollIntervalSeconds != intervalSec;
                this.watchedChats = nextChats;
                this.pollIntervalSeconds = intervalSec;
                this.lastError = "";
                if (!stopped.get() && workerThread != null && workerThread.isAlive()) {
                    if (!configChanged) {
                        this.state = "polling";
                        return;
                    }
                    // Interrupt sleeping worker so new chat list / interval takes effect immediately
                    stopLocked();
                }
                stopped.set(false);
                this.state = "polling";
                this.workerThread =
                        Thread.ofVirtual().name("lark-poller-" + userId).start(loop);
            } finally {
                lock.unlock();
            }
        }

        void markError(List<String> chats, int intervalSec, String error) {
            lock.lock();
            try {
                stopLocked();
                this.watchedChats = List.copyOf(chats);
                this.pollIntervalSeconds = intervalSec;
                this.state = "error";
                this.lastError = error == null ? "" : error;
            } finally {
                lock.unlock();
            }
        }

        void markPolled(Instant at, String error) {
            lock.lock();
            try {
                this.lastPollAt = at;
                if (error != null && !error.isBlank()) {
                    this.lastError = error;
                } else {
                    this.lastError = "";
                }
            } finally {
                lock.unlock();
            }
        }

        void stop() {
            lock.lock();
            try {
                stopLocked();
            } finally {
                lock.unlock();
            }
        }

        private void stopLocked() {
            stopped.set(true);
            if (workerThread != null) {
                workerThread.interrupt();
                workerThread = null;
            }
            this.state = "stopped";
        }

        boolean isStopped() {
            return stopped.get();
        }

        int pollIntervalSeconds() {
            lock.lock();
            try {
                return pollIntervalSeconds;
            } finally {
                lock.unlock();
            }
        }

        RuntimeState snapshot() {
            lock.lock();
            try {
                boolean running = !stopped.get() && workerThread != null && workerThread.isAlive();
                return new RuntimeState(running, state, watchedChats, pollIntervalSeconds, lastPollAt, lastError);
            } finally {
                lock.unlock();
            }
        }
    }
}
