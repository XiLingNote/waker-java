package com.waker.server.dws;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.dws.DwsAutoReplyLogRecord;
import com.waker.storage.dws.DwsAutoReplyLogRepository;
import com.waker.storage.dws.DwsAutoReplySettingsRecord;
import com.waker.storage.dws.DwsAutoReplySettingsRepository;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

/**
 * Manages per-employee DingTalk personal message takeover ({@code dws event +listen-im}) and
 * AI auto-reply / draft-approval workflows ({@code dws chat +messages-send --as user}).
 */
public final class DwsPersonalAssistantService implements AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DwsPersonalAssistantService.class);
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_RECONNECT_ATTEMPTS = 3;

    @FunctionalInterface
    public interface ReplyGenerator {
        String generate(
                String userId,
                DwsAutoReplySettingsRecord settings,
                DigitalEmployeeProfile employee,
                IncomingImEvent event);
    }

    public record IncomingImEvent(
            String eventKey,
            String listenKind,
            String eventType,
            String conversationId,
            String senderOpenId,
            String senderName,
            String content,
            String quotedContent,
            String messageId) {
        public IncomingImEvent(
                String eventKey,
                String listenKind,
                String eventType,
                String conversationId,
                String senderOpenId,
                String senderName,
                String content,
                String quotedContent) {
            this(eventKey, listenKind, eventType, conversationId, senderOpenId, senderName, content, quotedContent, "");
        }
    }

    public record RuntimeState(boolean running, String state, List<String> activeKinds, String lastError) {}

    public record ChatSummary(String chatId, String name, String chatMode, String description) {}

    public record ChatListResult(List<ChatSummary> chats, String notice) {}

    private final DwsAutoReplySettingsRepository settingsRepo;
    private final DwsAutoReplyLogRepository logRepo;
    private final DwsCliExecutor cliExecutor;
    private final DigitalEmployeeRegistry employeeRegistry;
    private final ReplyGenerator replyGenerator;
    private final Clock clock;

    private final ConcurrentHashMap<String, UserListenerGroup> listeners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RateLimiterState> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> selfRecipientByUser = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedChatList> chatListCache = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public DwsPersonalAssistantService(
            DwsAutoReplySettingsRepository settingsRepo,
            DwsAutoReplyLogRepository logRepo,
            DwsCliExecutor cliExecutor,
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            String defaultModelName) {
        this(
                settingsRepo,
                logRepo,
                cliExecutor,
                employeeRegistry,
                defaultLlmReplyGenerator(modelFactory, defaultModelName),
                Clock.systemUTC());
    }

    public DwsPersonalAssistantService(
            DwsAutoReplySettingsRepository settingsRepo,
            DwsAutoReplyLogRepository logRepo,
            DwsCliExecutor cliExecutor,
            DigitalEmployeeRegistry employeeRegistry,
            ReplyGenerator replyGenerator,
            Clock clock) {
        this.settingsRepo = Objects.requireNonNull(settingsRepo, "settingsRepo must not be null");
        this.logRepo = Objects.requireNonNull(logRepo, "logRepo must not be null");
        this.cliExecutor = Objects.requireNonNull(cliExecutor, "cliExecutor must not be null");
        this.employeeRegistry = employeeRegistry;
        this.replyGenerator = Objects.requireNonNull(replyGenerator, "replyGenerator must not be null");
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public DwsAutoReplySettingsRecord getSettings(String userId) {
        return settingsRepo.findByUser(userId).orElseGet(() -> DwsAutoReplySettingsRecord.defaults(userId));
    }

    public DwsAutoReplySettingsRecord updateSettings(String userId, DwsAutoReplySettingsRecord next) {
        DwsAutoReplySettingsRecord saved = settingsRepo.save(next);
        syncListeners(userId, saved);
        return saved;
    }

    public List<DwsAutoReplyLogRecord> listLogs(String userId, int limit) {
        return logRepo.listRecentByUser(userId, limit);
    }

    public List<DwsAutoReplyLogRecord> listLogs(String userId, String status, String query, int limit) {
        return logRepo.listRecentByUser(userId, status, query, limit);
    }

    public long countPendingDrafts(String userId) {
        return logRepo.countByUserAndStatus(userId, DwsAutoReplyLogRecord.STATUS_DRAFT);
    }

    public RuntimeState getRuntimeState(String userId) {
        UserListenerGroup group = listeners.get(userId);
        if (group == null) {
            return new RuntimeState(false, "stopped", List.of(), "");
        }
        return group.snapshot();
    }

    public RuntimeState startForUser(String userId) {
        DwsAutoReplySettingsRecord current = getSettings(userId);
        if (!current.enabled()) {
            current = settingsRepo.save(new DwsAutoReplySettingsRecord(
                    userId,
                    true,
                    current.mode(),
                    current.scope(),
                    current.employeeId(),
                    current.customInstructions(),
                    current.excludedSenders(),
                    current.maxRepliesPerHour(),
                    current.conversationCooldownSeconds(),
                    current.watchChatIds(),
                    current.forwardToUser(),
                    current.version(),
                    current.createdAt(),
                    clock.instant()));
        }
        syncListeners(userId, current);
        return getRuntimeState(userId);
    }

    public RuntimeState stopForUser(String userId) {
        stopListenersOnly(userId);
        DwsAutoReplySettingsRecord current = getSettings(userId);
        if (current.enabled()) {
            settingsRepo.save(new DwsAutoReplySettingsRecord(
                    userId,
                    false,
                    current.mode(),
                    current.scope(),
                    current.employeeId(),
                    current.customInstructions(),
                    current.excludedSenders(),
                    current.maxRepliesPerHour(),
                    current.conversationCooldownSeconds(),
                    current.watchChatIds(),
                    current.forwardToUser(),
                    current.version(),
                    current.createdAt(),
                    clock.instant()));
        }
        return getRuntimeState(userId);
    }

    public void stopListenersOnly(String userId) {
        UserListenerGroup group = listeners.remove(userId);
        if (group != null) {
            group.stopAll();
        }
    }

    /** Resumes DWS listeners for all persisted enabled users after startup when {@code dws} is present. */
    public void resumeEnabledAssistants() {
        if (closed.get() || !cliExecutor.isAvailable()) {
            return;
        }
        for (DwsAutoReplySettingsRecord settings : settingsRepo.listEnabled()) {
            if (settings.enabled()) {
                syncListeners(settings.userId(), settings);
            }
        }
    }

    public DwsAutoReplyLogRecord sendDraft(String userId, String logId, String editedReplyText) {
        DwsAutoReplyLogRecord existing = logRepo.findByIdAndUser(logId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "未找到对应的自动回复记录: " + logId));
        if (!DwsAutoReplyLogRecord.STATUS_DRAFT.equals(existing.status())) {
            throw new WakerException(ErrorCode.CONFLICT, "当前记录状态为 " + existing.status() + "，仅草稿状态支持发送");
        }
        String finalText = (editedReplyText != null && !editedReplyText.isBlank())
                ? editedReplyText.trim()
                : existing.replyText().trim();
        if (finalText.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "回复内容不能为空");
        }

        Instant now = clock.instant();
        int claimed = logRepo.transition(
                existing.id(),
                userId,
                DwsAutoReplyLogRecord.STATUS_DRAFT,
                DwsAutoReplyLogRecord.STATUS_SENDING,
                finalText,
                "正在通过 dws 发送...",
                now);
        if (claimed == 0) {
            throw new WakerException(ErrorCode.CONFLICT, "该草稿已被处理或正在发送中");
        }

        DwsCliExecutor.CommandOutcome outcome = sendReplyViaDws(
                userId,
                existing.listenKind(),
                existing.conversationId(),
                existing.senderOpenId(),
                finalText,
                existing.id());
        Instant doneAt = clock.instant();
        if (outcome.isSuccess()) {
            logRepo.transition(
                    existing.id(),
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_SENT,
                    finalText,
                    "已人工确认并通过个人钉钉发送",
                    doneAt);
        } else {
            logRepo.transition(
                    existing.id(),
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_FAILED,
                    finalText,
                    sanitizeError(outcome),
                    doneAt);
        }
        return logRepo.findByIdAndUser(existing.id(), userId).orElseThrow();
    }

    public DwsAutoReplyLogRecord discardDraft(String userId, String logId) {
        DwsAutoReplyLogRecord existing = logRepo.findByIdAndUser(logId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "未找到对应的自动回复记录: " + logId));
        int updated = logRepo.transition(
                existing.id(),
                userId,
                DwsAutoReplyLogRecord.STATUS_DRAFT,
                DwsAutoReplyLogRecord.STATUS_DISCARDED,
                null,
                "已人工丢弃草稿",
                clock.instant());
        if (updated == 0) {
            throw new WakerException(ErrorCode.CONFLICT, "当前记录状态为 " + existing.status() + "，无法丢弃");
        }
        return logRepo.findByIdAndUser(existing.id(), userId).orElseThrow();
    }

    /**
     * Parses one NDJSON line emitted by {@code dws event +listen-im --flatten --format ndjson} and runs the
     * deduplication, guardrails, AI generation, and draft/auto-send pipeline.
     */
    public Optional<DwsAutoReplyLogRecord> handleIncomingNdjsonLine(
            String userId, String listenKind, String ndjsonLine) {
        Optional<IncomingImEvent> eventOpt = parseIncomingEvent(listenKind, ndjsonLine);
        if (eventOpt.isEmpty()) {
            return Optional.empty();
        }
        return handleIncomingEvent(userId, eventOpt.get());
    }

    public Optional<DwsAutoReplyLogRecord> handleIncomingEvent(String userId, IncomingImEvent event) {
        if (event == null || event.content().isBlank()) {
            return Optional.empty();
        }
        DwsAutoReplySettingsRecord settings = getSettings(userId);
        if (!settings.enabled()) {
            return Optional.empty();
        }
        if ("group".equals(event.listenKind()) && !isWatchedGroup(settings.watchChatIdList(), event.conversationId())) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        String logId = "dwsr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);

        // 1. Excluded sender guardrail
        if (isExcludedSender(settings.excludedSenders(), event.senderName(), event.senderOpenId())) {
            DwsAutoReplyLogRecord skipped = new DwsAutoReplyLogRecord(
                    logId,
                    userId,
                    event.eventKey(),
                    event.listenKind(),
                    event.conversationId(),
                    event.senderOpenId(),
                    event.senderName(),
                    truncate(event.content(), 2000),
                    "",
                    DwsAutoReplyLogRecord.STATUS_SKIPPED,
                    "发件人在免打扰名单中",
                    now,
                    now);
            return logRepo.createIfAbsent(skipped) ? Optional.of(skipped) : Optional.empty();
        }

        // 2. Atomic event deduplication before invoking LLM
        DwsAutoReplyLogRecord placeholder = new DwsAutoReplyLogRecord(
                logId,
                userId,
                event.eventKey(),
                event.listenKind(),
                event.conversationId(),
                event.senderOpenId(),
                event.senderName(),
                truncate(event.content(), 2000),
                "",
                DwsAutoReplyLogRecord.STATUS_SENDING,
                "正在生成回复...",
                now,
                now);
        if (!logRepo.createIfAbsent(placeholder)) {
            return Optional.empty();
        }

        // 3. Rate limit & conversation cooldown check
        String conversationKey = !event.conversationId().isBlank() ? event.conversationId() : event.senderOpenId();
        String throttleReason = checkAndRecordRateLimit(
                userId, conversationKey, settings.maxRepliesPerHour(), settings.conversationCooldownSeconds(), now);
        if (throttleReason != null) {
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_SKIPPED,
                    "",
                    throttleReason,
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        // 4. Generate reply with employee persona + custom instructions
        DigitalEmployeeProfile employee = resolveEmployee(settings.employeeId());
        String generated;
        try {
            generated = replyGenerator.generate(userId, settings, employee, event);
        } catch (Exception ex) {
            log.warn("Failed to generate DWS auto-reply for userId={}: {}", userId, ex.getMessage());
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_FAILED,
                    "",
                    "AI 生成回复失败: " + ex.getClass().getSimpleName(),
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        String trimmedReply = generated == null ? "" : generated.trim();
        if (trimmedReply.isEmpty()
                || "[SKIP]".equalsIgnoreCase(trimmedReply)
                || "[IGNORE]".equalsIgnoreCase(trimmedReply)) {
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_SKIPPED,
                    "",
                    settings.isForwardMode() ? "模型判断该消息无需关注" : "模型判断该消息无需回复",
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        // 5. Forward mode: analyze and forward privately without replying in the source group
        if (settings.isForwardMode()) {
            return forwardAnalysisToUser(userId, settings, event, trimmedReply, logId);
        }

        // 6. Draft mode vs Auto-send mode
        if (!settings.autoSend()) {
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_DRAFT,
                    trimmedReply,
                    "已生成回复草稿，等待本人确认发送",
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }

        DwsCliExecutor.CommandOutcome outcome = sendReplyViaDws(
                userId, event.listenKind(), event.conversationId(), event.senderOpenId(), trimmedReply, logId);
        if (outcome.isSuccess()) {
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_SENT,
                    trimmedReply,
                    "已通过个人钉钉自动发送",
                    clock.instant());
        } else {
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_FAILED,
                    trimmedReply,
                    sanitizeError(outcome),
                    clock.instant());
        }
        return logRepo.findByIdAndUser(logId, userId);
    }

    public void syncListeners(String userId, DwsAutoReplySettingsRecord settings) {
        if (closed.get() || settings == null || !settings.enabled()) {
            stopListenersOnly(userId);
            return;
        }
        if (!cliExecutor.isAvailable()) {
            UserListenerGroup group = listeners.computeIfAbsent(userId, UserListenerGroup::new);
            group.markError("未检测到 dws 命令行工具，无法启动消息接管");
            return;
        }
        UserListenerGroup group = listeners.computeIfAbsent(userId, UserListenerGroup::new);
        List<String> targetKinds = new ArrayList<>();
        if (settings.listensDirect()) {
            targetKinds.add("direct");
        }
        if (settings.listensAtMe()) {
            targetKinds.add("at_me");
        }
        if (settings.listensGroup() && !settings.watchChatIdList().isEmpty()) {
            targetKinds.add("group");
        }
        group.reconcile(
                targetKinds,
                (kind, handle) -> startListenProcess(userId, kind, handle),
                (primaryKind, busHandle) -> startBusProcess(userId, primaryKind, busHandle));
    }

    private void startBusProcess(String userId, String primaryKind, ListenerHandle handle) {
        String eventKey =
                switch (primaryKind) {
                    case "direct" -> "user_im_message_receive_o2o_all";
                    case "group" -> "user_im_message_receive_group_all";
                    default -> "user_im_message_receive_at";
                };
        List<String> args = List.of("event", "consume", eventKey, "--foreground");
        Thread.startVirtualThread(() -> {
            int attempt = 0;
            while (!closed.get() && !handle.isStopped()) {
                Process process;
                try {
                    process = cliExecutor.startLongRunning(userId, args);
                    handle.attachProcess(process);
                } catch (Exception ex) {
                    log.warn("Failed to start DWS foreground bus for userId={}: {}", userId, ex.getMessage());
                    return;
                }

                Thread stderrThread =
                        Thread.startVirtualThread(() -> readListenerStderr(process.getErrorStream(), handle));
                Thread stdoutThread = Thread.startVirtualThread(() -> drainStreamQuietly(process.getInputStream()));

                int exitCode = -1;
                try {
                    exitCode = process.waitFor();
                    stdoutThread.join(2000);
                    stderrThread.join(2000);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    terminateGracefully(process);
                    return;
                }

                if (handle.isStopped() || closed.get()) {
                    return;
                }
                attempt++;
                String hint = handle.stderrHint();
                log.warn(
                        "DWS foreground bus exited unexpectedly: userId={} eventKey={} exitCode={} attempt={} hint={}",
                        userId,
                        eventKey,
                        exitCode,
                        attempt,
                        hint);
                if (attempt > MAX_RECONNECT_ATTEMPTS || isNonRetryableAuthError(hint)) {
                    return;
                }
                try {
                    Thread.sleep(5_000L * attempt);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    private static void drainStreamQuietly(InputStream stream) {
        byte[] buf = new byte[4096];
        try (InputStream in = stream) {
            while (in.read(buf) != -1) {
                // Discard bus stdout
            }
        } catch (IOException ignored) {
            // Stream closed on process exit
        }
    }

    private void startListenProcess(String userId, String listenKind, ListenerHandle handle) {
        String dwsKind =
                switch (listenKind) {
                    case "direct" -> "all-direct";
                    case "group" -> "all-group";
                    default -> "at-me";
                };
        List<String> args = List.of("event", "+listen-im", "--kind", dwsKind, "--format", "ndjson");
        Thread.startVirtualThread(() -> {
            int attempt = 0;
            while (!closed.get() && !handle.isStopped()) {
                Process process;
                try {
                    process = cliExecutor.startLongRunning(userId, args);
                    handle.attachProcess(process);
                } catch (Exception ex) {
                    handle.markError("启动 dws 监听失败: " + ex.getMessage());
                    return;
                }

                Thread stderrThread =
                        Thread.startVirtualThread(() -> readListenerStderr(process.getErrorStream(), handle));
                Thread stdoutThread = Thread.startVirtualThread(
                        () -> readListenerStdout(userId, listenKind, process.getInputStream(), handle));

                int exitCode = -1;
                try {
                    exitCode = process.waitFor();
                    stdoutThread.join(2000);
                    stderrThread.join(2000);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    terminateGracefully(process);
                    return;
                }

                if (handle.isStopped() || closed.get()) {
                    return;
                }
                attempt++;
                String hint = handle.stderrHint();
                log.warn(
                        "DWS listener exited unexpectedly: userId={} kind={} exitCode={} attempt={} hint={}",
                        userId,
                        listenKind,
                        exitCode,
                        attempt,
                        hint);
                if (attempt > MAX_RECONNECT_ATTEMPTS || isNonRetryableAuthError(hint)) {
                    String suffix = (hint != null && !hint.isBlank()) ? "（" + hint + "）" : "，请确认 DWS 登录态有效后重试";
                    handle.markError("钉钉监听进程异常退出（退出码 " + exitCode + "）" + suffix);
                    return;
                }
                handle.markError("监听中断（退出码 " + exitCode + "），正在第 " + attempt + " 次重连...");
                try {
                    Thread.sleep(5_000L * attempt);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    private static boolean isNonRetryableAuthError(String hint) {
        if (hint == null || hint.isBlank()) {
            return false;
        }
        String lower = hint.toLowerCase(Locale.ROOT);
        return lower.contains("not logged in")
                || lower.contains("token data not found")
                || lower.contains("unauthenticated");
    }

    private void readListenerStderr(InputStream errStream, ListenerHandle handle) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(errStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("[event] ready")) {
                    handle.markReady();
                } else {
                    String lower = line.toLowerCase(Locale.ROOT);
                    if (lower.contains("error")
                            || lower.contains("cause")
                            || lower.contains("unauthenticated")
                            || lower.contains("token")
                            || lower.contains("unknown flag")
                            || lower.contains("not logged in")) {
                        handle.recordStderrHint(truncate(line.trim(), 200));
                    }
                }
            }
        } catch (IOException ignored) {
            // Stream closed on process exit
        }
    }

    private void readListenerStdout(String userId, String listenKind, InputStream outStream, ListenerHandle handle) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(outStream, StandardCharsets.UTF_8))) {
            String line;
            while (!handle.isStopped() && (line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("{")) {
                    continue;
                }
                final String payloadLine = trimmed;
                Thread.startVirtualThread(() -> {
                    try {
                        handleIncomingNdjsonLine(userId, listenKind, payloadLine);
                    } catch (Exception ex) {
                        log.warn(
                                "Error handling incoming DWS IM event for userId={} kind={}: {}",
                                userId,
                                listenKind,
                                ex.getMessage());
                    }
                });
            }
        } catch (IOException ignored) {
            // Stream closed on process exit
        }
    }

    DwsCliExecutor.CommandOutcome sendReplyViaDws(
            String userId,
            String listenKind,
            String conversationId,
            String senderOpenId,
            String replyText,
            String idempotencyKey) {
        List<String> args = new ArrayList<>();
        args.add("chat");
        args.add("+messages-send");
        args.add("--as");
        args.add("user");
        if ("direct".equals(listenKind) && senderOpenId != null && !senderOpenId.isBlank()) {
            args.add("--open-dingtalk-id");
            args.add(senderOpenId.trim());
        } else if (conversationId != null && !conversationId.isBlank()) {
            args.add("--group");
            args.add(conversationId.trim());
        } else if (senderOpenId != null && !senderOpenId.isBlank()) {
            args.add("--open-dingtalk-id");
            args.add(senderOpenId.trim());
        } else {
            return new DwsCliExecutor.CommandOutcome(1, "", "缺少有效的接收者会话 ID 或发送者 ID", false);
        }
        args.add("--text");
        args.add(replyText);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            args.add("--idempotency-key");
            args.add(idempotencyKey);
        }
        args.add("--format");
        args.add("json");
        return cliExecutor.exec(userId, args, SEND_TIMEOUT);
    }

    private Optional<DwsAutoReplyLogRecord> forwardAnalysisToUser(
            String userId,
            DwsAutoReplySettingsRecord settings,
            IncomingImEvent event,
            String analysisText,
            String logId) {
        String target = resolveForwardTarget(userId, settings.forwardToUser());
        if (target.isBlank()) {
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_FAILED,
                    analysisText,
                    "未配置转发接收人且无法自动识别当前钉钉账号姓名",
                    clock.instant());
            return logRepo.findByIdAndUser(logId, userId);
        }
        String emojiNote = "";
        if (settings.isOkForwardMode()) {
            if (event.conversationId().isBlank() || event.messageId().isBlank()) {
                emojiNote = "（缺少消息 ID，未贴 OK 表情）";
            } else {
                DwsCliExecutor.CommandOutcome emojiOutcome =
                        addEmojiReactionViaDws(userId, event.conversationId(), event.messageId(), "OK");
                emojiNote =
                        emojiOutcome.isSuccess() ? "已回复 OK 表情并" : "（OK 表情回应失败: " + sanitizeError(emojiOutcome) + "）";
            }
        }
        String dmContent = formatForwardMessage(event, analysisText);
        DwsCliExecutor.CommandOutcome outcome = sendDmViaDws(userId, target, dmContent);
        if (outcome.isSuccess()) {
            String detail = settings.isOkForwardMode()
                    ? (emojiNote.startsWith("已回复") ? emojiNote + "私聊转发给 " + target : "已分析并私聊转发给 " + target + emojiNote)
                    : "已分析并私聊转发给 " + target;
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_SENT,
                    analysisText,
                    detail,
                    clock.instant());
        } else {
            logRepo.transition(
                    logId,
                    userId,
                    DwsAutoReplyLogRecord.STATUS_SENDING,
                    DwsAutoReplyLogRecord.STATUS_FAILED,
                    analysisText,
                    sanitizeError(outcome),
                    clock.instant());
        }
        return logRepo.findByIdAndUser(logId, userId);
    }

    DwsCliExecutor.CommandOutcome addEmojiReactionViaDws(
            String userId, String conversationId, String messageId, String emojiName) {
        List<String> args = List.of(
                "chat",
                "+messages-add-emoji",
                "--conversation-id",
                conversationId.trim(),
                "--msg-id",
                messageId.trim(),
                "--emoji",
                emojiName,
                "--yes",
                "--format",
                "json");
        return cliExecutor.exec(userId, args, SEND_TIMEOUT);
    }

    DwsCliExecutor.CommandOutcome sendDmViaDws(String userId, String targetNameOrId, String content) {
        List<String> args = List.of(
                "chat", "+dm", "--to", targetNameOrId.trim(), "--content", content, "--yes", "--format", "json");
        return cliExecutor.exec(userId, args, SEND_TIMEOUT);
    }

    /**
     * Sends a proactive direct message via {@code dws chat +dm} and returns a verified non-blank delivery receipt.
     * When {@code recipient} is explicitly supplied, it is used directly without falling back to {@code contact +me}
     * so invalid recipients fail deterministically.
     */
    public String sendDirectDmWithReceipt(String userId, String recipient, String content) {
        if (!cliExecutor.isAvailable()) {
            throw new IllegalStateException("DWS CLI 不可用");
        }
        String target =
                (recipient != null && !recipient.isBlank()) ? recipient.trim() : resolveForwardTarget(userId, "");
        if (target.isBlank()) {
            throw new IllegalStateException("未指定 DWS 接收人且无法自动识别当前授权钉钉账号姓名");
        }
        DwsCliExecutor.CommandOutcome outcome = sendDmViaDws(userId, target, content);
        if (!outcome.isSuccess()) {
            throw new IllegalStateException("DWS 私聊发送失败 (to=" + target + "): " + sanitizeError(outcome));
        }
        return parseDwsDmReceipt(outcome.stdout());
    }

    private static String parseDwsDmReceipt(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            throw new IllegalStateException("DWS 返回空回执");
        }
        String trimmed = stdout.trim();
        JsonNode root;
        try {
            root = JsonUtils.readTree(trimmed);
        } catch (Exception ex) {
            throw new IllegalStateException("DWS 返回空回执");
        }
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("DWS 返回空回执");
        }
        checkDwsErrorFields(root);
        JsonNode dataNode = root.get("data");
        if (dataNode != null && dataNode.isObject()) {
            checkDwsErrorFields(dataNode);
        }
        String receipt = findDwsReceiptId(root);
        if (receipt.isEmpty() && dataNode != null && dataNode.isObject()) {
            receipt = findDwsReceiptId(dataNode);
        }
        JsonNode resultNode = root.get("result");
        if (receipt.isEmpty() && resultNode != null && resultNode.isObject()) {
            checkDwsErrorFields(resultNode);
            receipt = findDwsReceiptId(resultNode);
        }
        if (!receipt.isEmpty()) {
            return receipt;
        }
        if (root.isEmpty()) {
            throw new IllegalStateException("DWS 返回空回执");
        }
        return "dws-ok:" + sha256Hex(trimmed).substring(0, 16);
    }

    private static void checkDwsErrorFields(JsonNode node) {
        if (node.has("errcode")
                && node.get("errcode").isNumber()
                && node.get("errcode").asInt() != 0) {
            String errmsg = node.path("errmsg").asText("").trim();
            throw new IllegalStateException(
                    "DWS 私聊返回错误: errcode=" + node.get("errcode").asInt() + ", errmsg=" + truncate(errmsg, 200));
        }
        if (node.has("ok") && node.get("ok").isBoolean() && !node.get("ok").asBoolean()) {
            String detail = firstNonBlank(node, "error", "errmsg", "message", "msg");
            throw new IllegalStateException("DWS 私聊返回失败: ok=false" + (detail.isEmpty() ? "" : ", " + detail));
        }
        if (node.has("success")
                && node.get("success").isBoolean()
                && !node.get("success").asBoolean()) {
            String detail = firstNonBlank(node, "error", "errmsg", "message", "msg");
            throw new IllegalStateException("DWS 私聊返回失败: success=false" + (detail.isEmpty() ? "" : ", " + detail));
        }
        if (node.hasNonNull("error")) {
            JsonNode err = node.get("error");
            String errText = err.isTextual() ? err.asText("").trim() : err.toString();
            if (!errText.isEmpty() && !"\"\"".equals(errText) && !"false".equalsIgnoreCase(errText)) {
                throw new IllegalStateException("DWS 私聊返回错误: " + truncate(errText, 200));
            }
        }
    }

    private static String findDwsReceiptId(JsonNode node) {
        return firstNonBlank(
                node, "messageId", "message_id", "msgId", "openMsgId", "openMessageId", "processQueryKey", "id");
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    public ChatListResult listChats(String userId, String query) {
        if (!cliExecutor.isAvailable()) {
            return new ChatListResult(List.of(), "未检测到 dws 命令行工具，请手动填写群会话 ID");
        }
        String trimmedQuery = query == null ? "" : query.trim();
        if (!trimmedQuery.isEmpty()) {
            DwsCliExecutor.CommandOutcome searchOutcome = cliExecutor.exec(
                    userId,
                    List.of("chat", "+chat-search", "--query", trimmedQuery, "--limit", "50", "--format", "json"),
                    SEND_TIMEOUT);
            if (searchOutcome.isSuccess()) {
                List<ChatSummary> searched = parseChatGroupsOutput(searchOutcome.stdout(), trimmedQuery);
                String notice = searched.isEmpty() ? "未找到名称匹配的钉钉群，请尝试其他关键词或手动输入群会话 ID" : "";
                return new ChatListResult(searched, notice);
            }
            CachedChatList cached = chatListCache.get(userId);
            if (cached != null && !cached.isExpired(clock.instant())) {
                List<ChatSummary> filtered = filterChats(cached.result().chats(), trimmedQuery);
                return new ChatListResult(filtered, filtered.isEmpty() ? "未找到匹配的钉钉群" : "");
            }
            return new ChatListResult(List.of(), "搜索钉钉群失败: " + sanitizeError(searchOutcome));
        }

        CachedChatList cached = chatListCache.get(userId);
        Instant now = clock.instant();
        if (cached != null && !cached.isExpired(now)) {
            return cached.result();
        }

        DwsCliExecutor.CommandOutcome outcome = cliExecutor.exec(
                userId, List.of("chat", "+my-groups", "--limit", "200", "--format", "json"), SEND_TIMEOUT);
        if (!outcome.isSuccess()) {
            return new ChatListResult(List.of(), "获取钉钉群列表失败: " + sanitizeError(outcome));
        }
        List<ChatSummary> chats = parseChatGroupsOutput(outcome.stdout(), "");
        String notice = chats.isEmpty()
                ? "未找到可用的钉钉群，请确认已授权登录个人钉钉或手动输入群会话 ID"
                : (chats.size() >= 200 ? "当前展示前 200 个群聊，如未找到目标群请使用上方关键词搜索" : "");
        ChatListResult result = new ChatListResult(chats, notice);
        chatListCache.put(userId, new CachedChatList(result, now.plusSeconds(120)));
        return result;
    }

    private static List<ChatSummary> filterChats(List<ChatSummary> chats, String query) {
        String lower = query.toLowerCase(Locale.ROOT);
        return chats.stream()
                .filter(c -> c.name().toLowerCase(Locale.ROOT).contains(lower)
                        || c.chatId().toLowerCase(Locale.ROOT).contains(lower))
                .toList();
    }

    private record CachedChatList(ChatListResult result, Instant expiresAt) {
        boolean isExpired(Instant now) {
            return now.isAfter(expiresAt);
        }
    }

    static List<ChatSummary> parseChatGroupsOutput(String stdout, String query) {
        if (stdout == null || stdout.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JsonUtils.mapper().readTree(stdout.trim());
            JsonNode items = root;
            if (root != null && root.isObject()) {
                for (String key : List.of("items", "chats", "groups", "list", "data")) {
                    if (root.has(key) && root.get(key).isArray()) {
                        items = root.get(key);
                        break;
                    }
                }
            }
            if (items == null || !items.isArray()) {
                return List.of();
            }
            String lowerQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
            List<ChatSummary> result = new ArrayList<>();
            for (JsonNode item : items) {
                if (!item.isObject()) {
                    continue;
                }
                String chatId = firstNonBlank(item, "openConversationId", "conversationId", "chatId", "id", "会话id");
                String name = firstNonBlank(item, "name", "title", "名称");
                if (chatId.isBlank()) {
                    continue;
                }
                if (name.isBlank()) {
                    name = chatId;
                }
                String type = firstNonBlank(item, "groupType", "conversationType", "type", "类型");
                String memberCount = firstNonBlank(item, "memberCount", "人数");
                String desc = memberCount.isBlank() ? "" : memberCount + " 人";
                if (!lowerQuery.isEmpty()
                        && !name.toLowerCase(Locale.ROOT).contains(lowerQuery)
                        && !chatId.toLowerCase(Locale.ROOT).contains(lowerQuery)) {
                    continue;
                }
                result.add(new ChatSummary(chatId, name, type.isBlank() ? "group" : type, desc));
            }
            return result;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String resolveForwardTarget(String userId, String configuredTarget) {
        if (configuredTarget != null && !configuredTarget.isBlank()) {
            return configuredTarget.trim();
        }
        String cached = selfRecipientByUser.get(userId);
        if (cached != null && !cached.isBlank()) {
            return cached;
        }
        DwsCliExecutor.CommandOutcome outcome =
                cliExecutor.exec(userId, List.of("contact", "+me", "--format", "json"), SEND_TIMEOUT);
        if (outcome.isSuccess() && outcome.stdout() != null && !outcome.stdout().isBlank()) {
            try {
                JsonNode node = JsonUtils.mapper().readTree(outcome.stdout().trim());
                JsonNode target = node.has("data") && node.get("data").isObject() ? node.get("data") : node;
                String name = firstNonBlank(target, "name", "userName", "nick");
                if (!name.isBlank()) {
                    selfRecipientByUser.put(userId, name);
                    return name;
                }
            } catch (Exception ignored) {
                // Fall back to empty string
            }
        }
        return "";
    }

    private static String formatForwardMessage(IncomingImEvent event, String analysisText) {
        StringBuilder sb = new StringBuilder();
        sb.append("**[群情监控分析]**\n");
        if (!event.conversationId().isBlank()) {
            sb.append("- **群会话**: `").append(event.conversationId()).append("`\n");
        }
        sb.append("- **发送人**: ").append(event.senderName()).append("\n");
        sb.append("- **分析结论**:\n").append(analysisText).append("\n\n");
        sb.append("> 原文摘要: ").append(truncate(event.content(), 300));
        return sb.toString();
    }

    private static boolean isWatchedGroup(List<String> watchChatIds, String conversationId) {
        if (watchChatIds == null || watchChatIds.isEmpty() || conversationId == null || conversationId.isBlank()) {
            return false;
        }
        String target = conversationId.trim();
        for (String watched : watchChatIds) {
            if (watched.trim().equals(target)) {
                return true;
            }
        }
        return false;
    }

    private static String firstNonBlank(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode v = node.get(key);
            if (v != null && !v.isNull()) {
                String text = v.isTextual() ? v.asText().trim() : v.asText("").trim();
                if (!text.isBlank()) {
                    return text;
                }
            }
        }
        return "";
    }

    static Optional<IncomingImEvent> parseIncomingEvent(String listenKind, String ndjsonLine) {
        if (ndjsonLine == null || ndjsonLine.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode node = JsonUtils.mapper().readTree(ndjsonLine.trim());
            if (node == null || !node.isObject()) {
                return Optional.empty();
            }
            String type = textOrEmpty(node, "type");
            String lowerType = type.toLowerCase(Locale.ROOT);
            if (!lowerType.isEmpty()
                    && (lowerType.contains("read")
                            || lowerType.contains("recall")
                            || lowerType.contains("reaction")
                            || lowerType.contains("member")
                            || lowerType.contains("disband"))) {
                return Optional.empty();
            }
            String content = textOrEmpty(node, "content");
            if (content.isBlank()) {
                return Optional.empty();
            }
            String conversationId = textOrEmpty(node, "conversation_id");
            String senderOpenId = textOrEmpty(node, "sender_open_dingtalk_id");
            String senderName = textOrEmpty(node, "sender");
            if (senderName.isBlank()) {
                senderName = senderOpenId;
            }
            String eventId = textOrEmpty(node, "event_id");
            String messageId = textOrEmpty(node, "message_id");
            String eventKey = !eventId.isBlank()
                    ? eventId
                    : (!messageId.isBlank()
                            ? messageId
                            : listenKind + ":" + conversationId + ":" + senderOpenId + ":" + content.hashCode());

            String quoted = "";
            JsonNode quotedNode = node.get("quoted_message");
            if (quotedNode != null && quotedNode.isObject()) {
                quoted = textOrEmpty(quotedNode, "content");
            }
            return Optional.of(new IncomingImEvent(
                    eventKey, listenKind, type, conversationId, senderOpenId, senderName, content, quoted, messageId));
        } catch (Exception ex) {
            return Optional.empty();
        }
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

    private String checkAndRecordRateLimit(
            String userId, String conversationKey, int maxPerHour, int cooldownSeconds, Instant now) {
        RateLimiterState state = rateLimiters.computeIfAbsent(userId, ignored -> new RateLimiterState());
        return state.tryAcquire(conversationKey, maxPerHour, cooldownSeconds, now);
    }

    private static ReplyGenerator defaultLlmReplyGenerator(WakerLlmModelFactory modelFactory, String defaultModelName) {
        return (userId, settings, employee, event) -> {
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
            if (settings.isForwardMode()) {
                sys.append("你正在作为员工的钉钉群情分析专员，实时监控指定钉钉群聊消息并向老板/员工汇报高价值信息。\n");
                sys.append("要求：\n");
                sys.append("1. 使用简体中文，直接输出简洁的分析要点与建议动作（控制在 300 字以内），不要加“分析如下：”等冗余前缀。\n");
                sys.append("2. 严格区分信息价值：若消息仅是日常寒暄、表情包、收到/好的等无实质内容，或与关注重点无关，请仅输出 [SKIP]。\n");
                sys.append("3. 严禁编造未在原文中出现的事实、数字或排期。\n");
            } else {
                sys.append("你正在作为员工本人的钉钉个人助理代为起草/回复钉钉消息。\n");
                sys.append("要求：\n");
                sys.append("1. 使用简体中文，语气自然、礼貌、简洁干练，直接给出回复正文，不要加任何“回复如下：”之类的前缀。\n");
                sys.append("2. 严禁虚构承诺、价格、排期或未核实的数据；拿不准的事项请礼貌说明稍后由本人确认。\n");
                sys.append("3. 如果对方发来的是无需回复的纯通知、表情、无意义刷屏或系统广播，请仅输出 [SKIP]。\n");
            }
            if (employee != null
                    && employee.systemPrompt() != null
                    && !employee.systemPrompt().isBlank()) {
                sys.append("\n参考数字员工人设（")
                        .append(employee.name())
                        .append("）：\n")
                        .append(truncate(employee.systemPrompt(), 800))
                        .append("\n");
            }
            if (settings.customInstructions() != null
                    && !settings.customInstructions().isBlank()) {
                sys.append("\n员工自定义回复规则：\n")
                        .append(settings.customInstructions())
                        .append("\n");
            }

            String sceneLabel =
                    switch (event.listenKind()) {
                        case "direct" -> "单聊消息";
                        case "group" -> "指定监控群消息";
                        default -> "群聊 @我 消息";
                    };
            StringBuilder userPrompt = new StringBuilder();
            userPrompt.append("消息场景：").append(sceneLabel).append("\n");
            userPrompt.append("发送人：").append(event.senderName()).append("\n");
            if (!event.quotedContent().isBlank()) {
                userPrompt
                        .append("引用原消息：")
                        .append(truncate(event.quotedContent(), 400))
                        .append("\n");
            }
            userPrompt.append("对方消息内容：\n").append(truncate(event.content(), 1500));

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

    private static String textOrEmpty(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v != null && v.isTextual()) ? v.asText().trim() : "";
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    private static String sanitizeError(DwsCliExecutor.CommandOutcome outcome) {
        if (outcome.timedOut()) {
            return "dws 发送超时";
        }
        String raw = (outcome.stderr() != null && !outcome.stderr().isBlank())
                ? outcome.stderr().trim()
                : (outcome.stdout() == null ? "" : outcome.stdout().trim());
        return raw.isEmpty() ? "dws 发送失败（退出码 " + outcome.exitCode() + "）" : truncate(raw, 240);
    }

    private static void terminateGracefully(Process process) {
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            for (UserListenerGroup group : List.copyOf(listeners.values())) {
                group.stopAll();
            }
            listeners.clear();
        }
    }

    @FunctionalInterface
    private interface ListenerStarter {
        void start(String kind, ListenerHandle handle);
    }

    private static final class ListenerHandle {
        private final String kind;
        private final AtomicBoolean stopped = new AtomicBoolean(false);
        private volatile Process process;
        private volatile boolean ready;
        private volatile String lastError = "";
        private volatile String stderrHint = "";

        ListenerHandle(String kind) {
            this.kind = kind;
        }

        void attachProcess(Process process) {
            this.process = process;
        }

        void markReady() {
            this.ready = true;
            this.lastError = "";
        }

        void markError(String err) {
            this.ready = false;
            this.lastError = err == null ? "" : err;
        }

        void recordStderrHint(String hint) {
            this.stderrHint = hint == null ? "" : hint;
            if (this.lastError.isBlank()) {
                this.lastError = this.stderrHint;
            }
        }

        String stderrHint() {
            return stderrHint;
        }

        boolean isStopped() {
            return stopped.get();
        }

        boolean isAlive() {
            Process p = this.process;
            return !stopped.get() && p != null && p.isAlive();
        }

        void stop() {
            if (stopped.compareAndSet(false, true)) {
                terminateGracefully(process);
            }
        }
    }

    @FunctionalInterface
    private interface BusStarter {
        void start(String primaryKind, ListenerHandle handle);
    }

    private static final class UserListenerGroup {
        private final String userId;
        private final ReentrantLock lock = new ReentrantLock();
        private final ConcurrentHashMap<String, ListenerHandle> handles = new ConcurrentHashMap<>();
        private ListenerHandle busHandle;
        private volatile String groupError = "";

        UserListenerGroup(String userId) {
            this.userId = userId;
        }

        void reconcile(List<String> desiredKinds, ListenerStarter starter, BusStarter busStarter) {
            lock.lock();
            try {
                this.groupError = "";
                if (desiredKinds.isEmpty()) {
                    if (busHandle != null) {
                        busHandle.stop();
                        busHandle = null;
                    }
                } else if (busHandle == null
                        || busHandle.isStopped()
                        || (!busHandle.isAlive() && !busHandle.lastError.isBlank())) {
                    if (busHandle != null) {
                        busHandle.stop();
                    }
                    busHandle = new ListenerHandle("bus");
                    busStarter.start(desiredKinds.get(0), busHandle);
                }
                for (String existingKind : List.copyOf(handles.keySet())) {
                    if (!desiredKinds.contains(existingKind)) {
                        ListenerHandle removed = handles.remove(existingKind);
                        if (removed != null) {
                            removed.stop();
                        }
                    }
                }
                for (String kind : desiredKinds) {
                    ListenerHandle current = handles.get(kind);
                    if (current == null
                            || current.isStopped()
                            || (!current.isAlive() && !current.lastError.isBlank())) {
                        if (current != null) {
                            current.stop();
                        }
                        ListenerHandle next = new ListenerHandle(kind);
                        handles.put(kind, next);
                        starter.start(kind, next);
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        void markError(String err) {
            lock.lock();
            try {
                this.groupError = err == null ? "" : err;
            } finally {
                lock.unlock();
            }
        }

        void stopAll() {
            lock.lock();
            try {
                if (busHandle != null) {
                    busHandle.stop();
                    busHandle = null;
                }
                for (ListenerHandle handle : List.copyOf(handles.values())) {
                    handle.stop();
                }
                handles.clear();
            } finally {
                lock.unlock();
            }
        }

        RuntimeState snapshot() {
            lock.lock();
            try {
                if (handles.isEmpty()) {
                    if (!groupError.isBlank()) {
                        return new RuntimeState(false, "error", List.of(), groupError);
                    }
                    return new RuntimeState(false, "stopped", List.of(), "");
                }
                List<String> active = new ArrayList<>();
                boolean anyReady = false;
                boolean anyAlive = false;
                String err = groupError;
                for (ListenerHandle h : handles.values()) {
                    if (h.isAlive()) {
                        anyAlive = true;
                        active.add(h.kind);
                    }
                    if (h.ready) {
                        anyReady = true;
                    }
                    if (err.isBlank() && !h.lastError.isBlank()) {
                        err = h.lastError;
                    }
                }
                String state = anyReady ? "listening" : (anyAlive ? "starting" : "error");
                return new RuntimeState(anyAlive, state, List.copyOf(active), err);
            } finally {
                lock.unlock();
            }
        }
    }

    private static final class RateLimiterState {
        private final ReentrantLock lock = new ReentrantLock();
        private final Deque<Instant> recentReplies = new ArrayDeque<>();
        private final ConcurrentHashMap<String, Instant> lastByConversation = new ConcurrentHashMap<>();

        String tryAcquire(String conversationKey, int maxPerHour, int cooldownSeconds, Instant now) {
            lock.lock();
            try {
                Instant oneHourAgo = now.minus(Duration.ofHours(1));
                while (!recentReplies.isEmpty() && recentReplies.peekFirst().isBefore(oneHourAgo)) {
                    recentReplies.pollFirst();
                }
                if (recentReplies.size() >= maxPerHour) {
                    return "已触发每小时自动回复上限（" + maxPerHour + " 条/小时）";
                }
                if (cooldownSeconds > 0 && conversationKey != null && !conversationKey.isBlank()) {
                    Instant last = lastByConversation.get(conversationKey);
                    if (last != null && Duration.between(last, now).getSeconds() < cooldownSeconds) {
                        return "会话处于冷却期内（" + cooldownSeconds + " 秒）";
                    }
                }
                recentReplies.addLast(now);
                if (conversationKey != null && !conversationKey.isBlank()) {
                    lastByConversation.put(conversationKey, now);
                }
                return null;
            } finally {
                lock.unlock();
            }
        }
    }
}
