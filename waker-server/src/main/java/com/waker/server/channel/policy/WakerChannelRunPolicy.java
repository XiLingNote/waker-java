package com.waker.server.channel.policy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.server.channel.bus.ChannelAttachment;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.InboundMessage;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.channel.ChannelConnectCodeRecord;
import com.waker.storage.channel.ChannelConnectCodeRepository;
import com.waker.storage.channel.ChannelConnectionRecord;
import com.waker.storage.channel.ChannelConnectionRepository;
import com.waker.storage.channel.ChannelThreadBindingRecord;
import com.waker.storage.channel.ChannelThreadBindingRepository;
import com.waker.storage.signal.ProactiveDigestRecord;
import com.waker.storage.signal.ProactiveDigestRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central IM message routing policy for Waker:
 * <ul>
 *   <li>Message deduplication via {@link ChannelDedupeStore}</li>
 *   <li>One-time {@code /connect <code>} account binding and per-user isolation</li>
 *   <li>Group/DM {@code @employee} task routing via {@link EmployeeMentionResolver}</li>
 *   <li>Proactive briefing reply wakeup preserving S09 {@code sessionId} and employee context</li>
 *   <li>Built-in slash commands ({@code /new}, {@code /status}, {@code /employees}, {@code /employee}, {@code /models}, {@code /help})</li>
 * </ul>
 */
public final class WakerChannelRunPolicy {

    private static final Logger log = LoggerFactory.getLogger(WakerChannelRunPolicy.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private record ProactiveWakeupTarget(String sessionId, String employeeId, String digestId) {}

    private record ResolvedRoute(String employeeId, String sessionId, String threadId) {}

    private final ChannelMessageBus bus;
    private final ChannelConnectCodeRepository connectCodeRepository;
    private final ChannelConnectionRepository connectionRepository;
    private final ChannelThreadBindingRepository threadBindingRepository;
    private final ProactiveDigestRepository digestRepository;
    private final DigitalEmployeeRegistry employeeRegistry;
    private final ChannelAgentBridge agentBridge;
    private final ProactiveSessionTracker sessionTracker;
    private final ChannelDedupeStore dedupeStore;
    private final Set<String> botAliases;

    public WakerChannelRunPolicy(
            ChannelMessageBus bus,
            ChannelConnectCodeRepository connectCodeRepository,
            ChannelConnectionRepository connectionRepository,
            ChannelThreadBindingRepository threadBindingRepository,
            ProactiveDigestRepository digestRepository,
            DigitalEmployeeRegistry employeeRegistry,
            ChannelAgentBridge agentBridge,
            ProactiveSessionTracker sessionTracker,
            ChannelDedupeStore dedupeStore,
            Set<String> botAliases) {
        this.bus = Objects.requireNonNull(bus, "bus must not be null");
        this.connectCodeRepository =
                Objects.requireNonNull(connectCodeRepository, "connectCodeRepository must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.threadBindingRepository =
                Objects.requireNonNull(threadBindingRepository, "threadBindingRepository must not be null");
        this.digestRepository = digestRepository;
        this.employeeRegistry = Objects.requireNonNull(employeeRegistry, "employeeRegistry must not be null");
        this.agentBridge = Objects.requireNonNull(agentBridge, "agentBridge must not be null");
        this.sessionTracker = sessionTracker == null ? new ProactiveSessionTracker() : sessionTracker;
        this.dedupeStore = dedupeStore == null ? new ChannelDedupeStore() : dedupeStore;
        this.botAliases = (botAliases == null || botAliases.isEmpty())
                ? EmployeeMentionResolver.DEFAULT_BOT_ALIASES
                : Set.copyOf(botAliases);
        this.bus.subscribeInbound(this::handleInbound);
    }

    public void handleInbound(InboundMessage message) {
        if (message == null) {
            return;
        }
        if (!dedupeStore.tryClaim(message.channelType(), message.messageId())) {
            log.debug(
                    "Skipping duplicate inbound message channel={} id={}", message.channelType(), message.messageId());
            return;
        }

        // 1. Check /connect <code> first (allowed before account binding)
        Optional<String> connectCode = ChannelCommands.extractConnectCode(message.text());
        if (connectCode.isPresent()) {
            handleConnect(message, connectCode.get());
            return;
        }

        // 2. Verify connected Waker owner userId
        Optional<ChannelConnectionRecord> connectionOpt =
                connectionRepository.findConnectedByProviderAndExternalAccount(
                        message.channelType(), message.externalUserId());
        if (connectionOpt.isEmpty()) {
            reply(message, null, "当前账号尚未绑定 Waker。请先在 Web 端「设置 -> IM 渠道」生成绑定码，然后在此发送 `/connect <绑定码>` 完成绑定。");
            return;
        }

        String userId = connectionOpt.get().ownerUserId();
        TraceContext trace = TraceContext.current().withUserId(userId);
        if (trace.traceId() == null || trace.traceId().isBlank()) {
            trace = trace.withTraceId(TraceContext.generateTraceId());
        }

        try (TraceContext.Scope ignored = trace.openScope()) {
            // 3. Detect explicit proactive briefing reply wakeup (replyToMessageId or [digest:]/[session:] markers)
            Optional<ProactiveWakeupTarget> proactiveWakeup = resolveProactiveWakeup(message, userId);

            // 4. Resolve @employee mention (preserving group @employee dispatch)
            EmployeeMentionResolver.Resolution mention =
                    EmployeeMentionResolver.resolve(message.text(), employeeRegistry, botAliases);

            if (mention.status() == EmployeeMentionResolver.Status.UNKNOWN_EMPLOYEE) {
                reply(message, null, buildUnknownEmployeeReply(mention.targetMention()));
                return;
            }
            if (mention.status() == EmployeeMentionResolver.Status.DISABLED_EMPLOYEE) {
                DigitalEmployeeProfile disabledEmp = mention.employee();
                reply(
                        message,
                        null,
                        "数字员工 **"
                                + disabledEmp.name()
                                + "** (`"
                                + disabledEmp.employeeId()
                                + "`) 当前已停用，无法指派任务。\n"
                                + formatAvailableEmployeesList());
                return;
            }

            DigitalEmployeeProfile explicitEmployee =
                    mention.status() == EmployeeMentionResolver.Status.MATCHED ? mention.employee() : null;
            String cleanText = mention.remainingText().trim();

            // 5. Handle slash commands
            if (ChannelCommands.isKnownCommand(cleanText)) {
                handleCommand(message, userId, explicitEmployee, cleanText);
                return;
            }

            if (cleanText.isEmpty() && message.attachments().isEmpty()) {
                if (explicitEmployee != null) {
                    reply(
                            message,
                            null,
                            "请补充需要指派给 **"
                                    + explicitEmployee.name()
                                    + "** (`"
                                    + explicitEmployee.employeeId()
                                    + "`) 的具体任务内容。");
                }
                return;
            }

            // 6. Resolve active (employeeId, sessionId, threadId)
            ResolvedRoute route = resolveExecutionRoute(message, userId, explicitEmployee, proactiveWakeup);
            try (TraceContext.Scope ignoredThread =
                    trace.withThreadId(route.threadId()).openScope()) {
                ChannelAgentBridge.AgentTurnResult result = agentBridge.executeTurn(
                        userId,
                        route.employeeId(),
                        route.sessionId(),
                        route.threadId(),
                        cleanText,
                        message.attachments());
                String formattedReply = result.requiresApproval()
                        ? formatApprovalRequiredReply(result.employee(), result.replyText(), result.pendingApprovals())
                        : formatEmployeeReply(result.employee(), result.replyText());
                reply(message, route.threadId(), formattedReply, result.outboundAttachments());
            }
        } catch (Exception ex) {
            log.error(
                    "Failed to process IM message channel={} chatId={} userId={}",
                    message.channelType(),
                    message.externalChatId(),
                    userId,
                    ex);
            reply(message, null, "处理消息时出现异常，请稍后重试。");
        }
    }

    private void handleConnect(InboundMessage message, String code) {
        Optional<ChannelConnectCodeRecord> consumedOpt =
                connectCodeRepository.consumeCode(message.channelType(), code, Instant.now());
        if (consumedOpt.isEmpty()) {
            reply(message, null, "绑定码无效或已过期，请在 Web 端重新生成后发送 `/connect <绑定码>`。");
            return;
        }

        ChannelConnectCodeRecord consumed = consumedOpt.get();
        String ownerUserId = consumed.ownerUserId();
        String senderName = message.senderName() == null || message.senderName().isBlank()
                ? message.externalUserId()
                : message.senderName();
        String workspaceId = stringMeta(message.metadata(), "corp_id");
        String workspaceName = stringMeta(message.metadata(), "workspace_name");

        Map<String, Object> connMeta = parseMap(consumed.metadataJson());
        connMeta.put("last_chat_id", message.externalChatId());
        String webhook = stringMeta(message.metadata(), "session_webhook");
        if (webhook != null && !webhook.isBlank()) {
            connMeta.put("session_webhook", webhook);
        }

        connectionRepository.upsertConnected(
                ownerUserId,
                message.channelType(),
                message.externalUserId(),
                senderName,
                workspaceId,
                workspaceName,
                "[]",
                JsonUtils.toJson(connMeta));

        String defaultEmployeeId = resolveEnabledEmployeeId(agentBridge.defaultEmployeeId());
        ChannelThreadBindingRecord binding = createAndBindNewThread(message, ownerUserId, defaultEmployeeId, Map.of());
        log.info(
                "Bound IM account channel={} externalUser={} -> userId={} threadId={} employeeId={}",
                message.channelType(),
                message.externalUserId(),
                ownerUserId,
                binding.threadId(),
                binding.employeeId());
        reply(
                message,
                binding.threadId(),
                "绑定成功！您后续在此发送的对话将自动同步到 Waker（当前会话 ID: `"
                        + binding.threadId()
                        + "`，默认员工: `"
                        + binding.employeeId()
                        + "`）。\n群聊中可使用 `@<员工ID> <任务>` 直接派活（如 `@ops-oncall 排查内存`），发送 `/employees` 查看可用数字员工，`/help` 查看全部指令。");
    }

    private void handleCommand(
            InboundMessage message, String userId, DigitalEmployeeProfile explicitEmployee, String normalizedText) {
        String cmd = ChannelCommands.commandName(normalizedText);
        switch (cmd) {
            case "/new" -> {
                String targetEmployee = explicitEmployee != null
                        ? explicitEmployee.employeeId()
                        : resolveCurrentBoundEmployeeOrDefault(message, userId);
                Map<String, Object> existingMeta = threadBindingRepository
                        .findByChannelAndExternal(
                                message.channelType(), message.externalChatId(), message.externalUserId())
                        .map(b -> parseMap(b.metadataJson()))
                        .orElseGet(LinkedHashMap::new);
                ChannelThreadBindingRecord binding =
                        createAndBindNewThread(message, userId, targetEmployee, existingMeta);
                reply(
                        message,
                        binding.threadId(),
                        "已为您开启新会话（ID: `" + binding.threadId() + "`，当前数字员工: `" + binding.employeeId() + "`）。");
            }
            case "/status" -> {
                Optional<ChannelThreadBindingRecord> binding = threadBindingRepository.findByChannelAndExternal(
                        message.channelType(), message.externalChatId(), message.externalUserId());
                String currentThread =
                        binding.map(ChannelThreadBindingRecord::threadId).orElse("尚未创建");
                String currentSession =
                        binding.map(ChannelThreadBindingRecord::sessionId).orElse("尚未创建");
                String currentEmployee =
                        binding.map(ChannelThreadBindingRecord::employeeId).orElse(agentBridge.defaultEmployeeId());
                reply(
                        message,
                        binding.map(ChannelThreadBindingRecord::threadId).orElse(null),
                        "渠道状态正常\n- 渠道: `"
                                + message.channelType()
                                + "`\n- 会话类型: `"
                                + (message.groupChat() ? "群聊" : "单聊")
                                + "`\n- 绑定用户: `"
                                + userId
                                + "`\n- 当前员工: `"
                                + currentEmployee
                                + "`\n- 当前线程: `"
                                + currentThread
                                + "`\n- 当前 Session: `"
                                + currentSession
                                + "`");
            }
            case "/employees" -> reply(
                    message,
                    null,
                    formatAvailableEmployeesList()
                            + "\n\n派活方式：发送 `@<员工ID> <任务描述>`（如 `@ops-oncall 排查内存`）或 `/employee <员工ID>` 切换默认接待员工。");
            case "/employee" -> {
                String arg = ChannelCommands.commandArgument(normalizedText);
                if (arg.isEmpty()) {
                    reply(message, null, "请指定数字员工 ID，例如 `/employee ops-oncall`。\n" + formatAvailableEmployeesList());
                    return;
                }
                Optional<DigitalEmployeeProfile> targetOpt = employeeRegistry.findById(arg);
                if (targetOpt.isEmpty()) {
                    reply(message, null, buildUnknownEmployeeReply(arg));
                    return;
                }
                DigitalEmployeeProfile target = targetOpt.get();
                if (!target.enabled()) {
                    reply(message, null, "数字员工 **" + target.name() + "** (`" + target.employeeId() + "`) 当前已停用。");
                    return;
                }
                ChannelThreadBindingRecord switched =
                        switchOrCreateEmployeeSlot(message, userId, target.employeeId(), Optional.empty());
                reply(
                        message,
                        switched.threadId(),
                        "已切换当前会话接待员工为 **"
                                + target.name()
                                + "** (`"
                                + target.employeeId()
                                + "`，会话 ID: `"
                                + switched.sessionId()
                                + "`)。");
            }
            case "/models" -> {
                List<String> models = agentBridge.listAvailableModels();
                String formatted = models.isEmpty() ? "默认模型" : String.join(", ", models);
                reply(message, null, "当前可用模型: " + formatted);
            }
            case "/approvals" -> {
                List<ToolApprovalRecord> pending = agentBridge.listPendingApprovals(userId);
                reply(message, null, formatPendingApprovalsList(pending));
            }
            case "/approve", "/reject" -> {
                boolean approve = "/approve".equals(cmd);
                String arg = ChannelCommands.commandArgument(normalizedText);
                ApprovalCommandArgs parsed = parseApprovalCommandArgs(arg);
                try {
                    Optional<ChannelAgentBridge.ApprovalDecisionOutcome> outcomeOpt =
                            agentBridge.decideApproval(userId, parsed.approvalId(), approve, parsed.note());
                    if (outcomeOpt.isEmpty()) {
                        reply(
                                message,
                                null,
                                parsed.approvalId() == null
                                        ? "当前没有待您审批的高危工具请求。"
                                        : "未找到审批单号 `" + parsed.approvalId() + "`，请发送 `/approvals` 查看待审批列表。");
                        return;
                    }
                    ChannelAgentBridge.ApprovalDecisionOutcome outcome = outcomeOpt.get();
                    if (outcome.requiresApproval()) {
                        reply(
                                message,
                                null,
                                formatApprovalRequiredReply(
                                        outcome.employee(), outcome.replyText(), outcome.pendingApprovals()));
                        return;
                    }
                    String actionLabel = approve ? "已批准并执行" : "已拒绝执行";
                    String decisionHeader = outcome.decidedApproval() != null
                            ? actionLabel
                                    + "（单号 `"
                                    + outcome.decidedApproval().id()
                                    + "`，工具 `"
                                    + outcome.decidedApproval().toolName()
                                    + "`）"
                            : actionLabel;
                    String body = outcome.replyText().isBlank()
                            ? decisionHeader
                            : decisionHeader + "\n\n" + outcome.replyText();
                    reply(message, null, formatEmployeeReply(outcome.employee(), body));
                } catch (WakerException ex) {
                    reply(message, null, "审批处理失败：" + ex.getMessage());
                }
            }
            case "/help" -> reply(
                    message,
                    null,
                    "可用指令：\n"
                            + "- `@<员工ID> <任务>` 直接指派群内/私聊数字员工（如 `@ops-oncall 排查告警`）\n"
                            + "- `/connect <绑定码>` 绑定 Waker Web 账号\n"
                            + "- `/approvals` 查看当前待审批的高危工具/钉钉写操作\n"
                            + "- `/approve [单号] [备注]` 批准并继续执行待审批操作（不填单号默认批准最近一条）\n"
                            + "- `/reject [单号] [原因]` 拒绝执行待审批操作\n"
                            + "- `/employees` 查看已启用的数字员工列表\n"
                            + "- `/employee <员工ID>` 切换当前会话默认员工\n"
                            + "- `/new` 开启新会话\n"
                            + "- `/status` 查看当前绑定与会话/Session 状态\n"
                            + "- `/models` 查看可用模型列表\n"
                            + "- `/help` 查看帮助");
            default -> {
                ResolvedRoute route = resolveExecutionRoute(message, userId, explicitEmployee, Optional.empty());
                ChannelAgentBridge.AgentTurnResult result = agentBridge.executeTurn(
                        userId,
                        route.employeeId(),
                        route.sessionId(),
                        route.threadId(),
                        normalizedText,
                        message.attachments());
                String formatted = result.requiresApproval()
                        ? formatApprovalRequiredReply(result.employee(), result.replyText(), result.pendingApprovals())
                        : formatEmployeeReply(result.employee(), result.replyText());
                reply(message, route.threadId(), formatted, result.outboundAttachments());
            }
        }
    }

    private Optional<ProactiveWakeupTarget> resolveProactiveWakeup(InboundMessage message, String userId) {
        // 1. Reply-to message ID correlation
        String replyToId = message.replyToMessageId();
        if (replyToId != null && !replyToId.isBlank()) {
            Optional<ProactiveSessionTracker.ProactiveContext> tracked =
                    sessionTracker.findByReplyMessageId(message.channelType(), replyToId);
            if (tracked.isPresent() && Objects.equals(userId, tracked.get().userId())) {
                ProactiveSessionTracker.ProactiveContext ctx = tracked.get();
                return Optional.of(new ProactiveWakeupTarget(ctx.sessionId(), ctx.employeeId(), ctx.digestId()));
            }
        }

        // 2. Explicit [digest:<id>] marker in message text
        Optional<String> digestMarker = ChannelCommands.extractDigestMarker(message.text());
        if (digestMarker.isPresent()) {
            String digestId = digestMarker.get();
            if (digestRepository != null) {
                Optional<ProactiveDigestRecord> digestOpt = digestRepository.findByIdAndUser(digestId, userId);
                if (digestOpt.isPresent()) {
                    ProactiveDigestRecord d = digestOpt.get();
                    return Optional.of(new ProactiveWakeupTarget(d.sessionId(), d.employeeId(), d.id()));
                }
            }
            Optional<ProactiveSessionTracker.ProactiveContext> tracked = sessionTracker.findByDigestId(digestId);
            if (tracked.isPresent() && Objects.equals(userId, tracked.get().userId())) {
                ProactiveSessionTracker.ProactiveContext ctx = tracked.get();
                return Optional.of(new ProactiveWakeupTarget(ctx.sessionId(), ctx.employeeId(), ctx.digestId()));
            }
        }

        // 3. Explicit [session:<id>] marker in message text
        Optional<String> sessionMarker = ChannelCommands.extractSessionMarker(message.text());
        if (sessionMarker.isPresent()) {
            String sessId = sessionMarker.get();
            if (digestRepository != null) {
                Optional<ProactiveDigestRecord> digestOpt = digestRepository.findBySessionId(sessId);
                if (digestOpt.isPresent()
                        && Objects.equals(userId, digestOpt.get().userId())) {
                    ProactiveDigestRecord d = digestOpt.get();
                    return Optional.of(new ProactiveWakeupTarget(d.sessionId(), d.employeeId(), d.id()));
                }
            }
            Optional<ProactiveSessionTracker.ProactiveContext> tracked = sessionTracker.findBySessionId(sessId);
            if (tracked.isPresent() && Objects.equals(userId, tracked.get().userId())) {
                ProactiveSessionTracker.ProactiveContext ctx = tracked.get();
                return Optional.of(new ProactiveWakeupTarget(ctx.sessionId(), ctx.employeeId(), ctx.digestId()));
            }
        }

        return Optional.empty();
    }

    private ResolvedRoute resolveExecutionRoute(
            InboundMessage message,
            String userId,
            DigitalEmployeeProfile explicitEmployee,
            Optional<ProactiveWakeupTarget> proactiveWakeup) {
        Optional<ChannelThreadBindingRecord> existingOpt = threadBindingRepository.findByChannelAndExternal(
                message.channelType(), message.externalChatId(), message.externalUserId());
        Optional<ChannelThreadBindingRecord> ownedBinding = existingOpt.filter(b -> Objects.equals(userId, b.userId()));

        if (proactiveWakeup.isPresent()) {
            ProactiveWakeupTarget wakeup = proactiveWakeup.get();
            String targetEmployee = explicitEmployee != null
                    ? explicitEmployee.employeeId()
                    : resolveEnabledEmployeeId(wakeup.employeeId());
            String threadId = ownedBinding
                    .map(ChannelThreadBindingRecord::threadId)
                    .orElseGet(() -> agentBridge.createThread(
                            userId,
                            "Proactive Follow-up",
                            targetEmployee,
                            Map.of("source", "channel_proactive_wakeup", "proactive_session_id", wakeup.sessionId())));
            Map<String, Object> meta =
                    ownedBinding.map(b -> parseMap(b.metadataJson())).orElseGet(LinkedHashMap::new);
            enrichInboundMetadata(meta, message);
            Map<String, Object> employeeThreads = extractNestedMap(meta.get("employee_threads"));
            employeeThreads.put(targetEmployee, Map.of("thread_id", threadId, "session_id", wakeup.sessionId()));
            meta.put("employee_threads", employeeThreads);

            ChannelThreadBindingRecord updated = threadBindingRepository.upsert(
                    userId,
                    message.channelType(),
                    message.externalChatId(),
                    message.externalUserId(),
                    threadId,
                    wakeup.sessionId(),
                    targetEmployee,
                    JsonUtils.toJson(meta));
            return new ResolvedRoute(updated.employeeId(), updated.sessionId(), updated.threadId());
        }

        if (ownedBinding.isEmpty()) {
            String targetEmployee = explicitEmployee != null
                    ? explicitEmployee.employeeId()
                    : resolveEnabledEmployeeId(agentBridge.defaultEmployeeId());
            ChannelThreadBindingRecord created = createAndBindNewThread(message, userId, targetEmployee, Map.of());
            return new ResolvedRoute(created.employeeId(), created.sessionId(), created.threadId());
        }

        ChannelThreadBindingRecord binding = ownedBinding.get();
        if (explicitEmployee == null) {
            String activeEmployee = resolveEnabledEmployeeId(binding.employeeId());
            refreshBindingMetadataIfNeeded(binding, message, activeEmployee);
            return new ResolvedRoute(activeEmployee, binding.sessionId(), binding.threadId());
        }

        String requestedEmployeeId = explicitEmployee.employeeId();
        if (requestedEmployeeId.equals(binding.employeeId())) {
            refreshBindingMetadataIfNeeded(binding, message, requestedEmployeeId);
            return new ResolvedRoute(requestedEmployeeId, binding.sessionId(), binding.threadId());
        }

        ChannelThreadBindingRecord switched =
                switchOrCreateEmployeeSlot(message, userId, requestedEmployeeId, Optional.of(binding));
        return new ResolvedRoute(switched.employeeId(), switched.sessionId(), switched.threadId());
    }

    private ChannelThreadBindingRecord switchOrCreateEmployeeSlot(
            InboundMessage message,
            String userId,
            String targetEmployeeId,
            Optional<ChannelThreadBindingRecord> existingBindingOpt) {
        Optional<ChannelThreadBindingRecord> bindingOpt = existingBindingOpt.isPresent()
                ? existingBindingOpt
                : threadBindingRepository
                        .findByChannelAndExternal(
                                message.channelType(), message.externalChatId(), message.externalUserId())
                        .filter(b -> Objects.equals(userId, b.userId()));

        Map<String, Object> meta =
                bindingOpt.map(b -> parseMap(b.metadataJson())).orElseGet(LinkedHashMap::new);
        enrichInboundMetadata(meta, message);

        Map<String, Object> employeeThreads = extractNestedMap(meta.get("employee_threads"));
        String slotThreadId = null;
        String slotSessionId = null;
        Object rawSlot = employeeThreads.get(targetEmployeeId);
        if (rawSlot instanceof Map<?, ?> slotMap) {
            slotThreadId = stringObj(slotMap.get("thread_id"));
            slotSessionId = stringObj(slotMap.get("session_id"));
        }

        if (slotThreadId == null || slotThreadId.isBlank()) {
            slotThreadId = createEmployeeThread(message, userId, targetEmployeeId);
        }
        if (slotSessionId == null || slotSessionId.isBlank()) {
            slotSessionId = slotThreadId;
        }
        employeeThreads.put(targetEmployeeId, Map.of("thread_id", slotThreadId, "session_id", slotSessionId));
        meta.put("employee_threads", employeeThreads);

        return threadBindingRepository.upsert(
                userId,
                message.channelType(),
                message.externalChatId(),
                message.externalUserId(),
                slotThreadId,
                slotSessionId,
                targetEmployeeId,
                JsonUtils.toJson(meta));
    }

    private ChannelThreadBindingRecord createAndBindNewThread(
            InboundMessage message, String userId, String employeeId, Map<String, Object> baseMeta) {
        String threadId = createEmployeeThread(message, userId, employeeId);
        Map<String, Object> bindingMeta = new LinkedHashMap<>(baseMeta == null ? Map.of() : baseMeta);
        enrichInboundMetadata(bindingMeta, message);
        Map<String, Object> employeeThreads = extractNestedMap(bindingMeta.get("employee_threads"));
        employeeThreads.put(employeeId, Map.of("thread_id", threadId, "session_id", threadId));
        bindingMeta.put("employee_threads", employeeThreads);

        return threadBindingRepository.upsert(
                userId,
                message.channelType(),
                message.externalChatId(),
                message.externalUserId(),
                threadId,
                threadId,
                employeeId,
                JsonUtils.toJson(bindingMeta));
    }

    private String createEmployeeThread(InboundMessage message, String userId, String employeeId) {
        Map<String, Object> threadMeta = new LinkedHashMap<>();
        threadMeta.put("source", "channel");
        threadMeta.put("channel_type", message.channelType());
        threadMeta.put("external_chat_id", message.externalChatId());
        threadMeta.put("external_user_id", message.externalUserId());
        threadMeta.put("employee_id", employeeId);
        String title = message.channelType().toUpperCase() + " - " + employeeId;
        return agentBridge.createThread(userId, title, employeeId, threadMeta);
    }

    private void refreshBindingMetadataIfNeeded(
            ChannelThreadBindingRecord binding, InboundMessage message, String resolvedEmployeeId) {
        String incomingWebhook = stringMeta(message.metadata(), "session_webhook");
        String incomingWsName = stringMeta(message.metadata(), "workspace_name");
        boolean needsEmployeeFix = !Objects.equals(resolvedEmployeeId, binding.employeeId());
        if (!needsEmployeeFix && incomingWebhook == null && incomingWsName == null) {
            return;
        }
        Map<String, Object> meta = parseMap(binding.metadataJson());
        String existingWebhook = stringObj(meta.get("session_webhook"));
        String existingWsName = stringObj(meta.get("workspace_name"));
        boolean metaChanged = false;
        if (incomingWebhook != null && !incomingWebhook.equals(existingWebhook)) {
            meta.put("session_webhook", incomingWebhook);
            metaChanged = true;
        }
        if (incomingWsName != null && !incomingWsName.equals(existingWsName)) {
            meta.put("workspace_name", incomingWsName);
            metaChanged = true;
        }
        if (needsEmployeeFix || metaChanged) {
            threadBindingRepository.upsert(
                    binding.userId(),
                    binding.channelType(),
                    binding.externalChatId(),
                    binding.externalUserId(),
                    binding.threadId(),
                    binding.sessionId(),
                    resolvedEmployeeId,
                    JsonUtils.toJson(meta));
        }
    }

    private String resolveCurrentBoundEmployeeOrDefault(InboundMessage message, String userId) {
        return threadBindingRepository
                .findByChannelAndExternal(message.channelType(), message.externalChatId(), message.externalUserId())
                .filter(b -> Objects.equals(userId, b.userId()))
                .map(b -> resolveEnabledEmployeeId(b.employeeId()))
                .orElseGet(() -> resolveEnabledEmployeeId(agentBridge.defaultEmployeeId()));
    }

    private String resolveEnabledEmployeeId(String candidateId) {
        if (candidateId != null && !candidateId.isBlank()) {
            Optional<DigitalEmployeeProfile> found = employeeRegistry.findById(candidateId.trim());
            if (found.isPresent() && found.get().enabled()) {
                return found.get().employeeId();
            }
        }
        String fallback = agentBridge.defaultEmployeeId();
        Optional<DigitalEmployeeProfile> defaultEmp = employeeRegistry.findById(fallback);
        if (defaultEmp.isPresent() && defaultEmp.get().enabled()) {
            return defaultEmp.get().employeeId();
        }
        return employeeRegistry.findEnabled().stream()
                .findFirst()
                .map(DigitalEmployeeProfile::employeeId)
                .orElse(fallback);
    }

    private String buildUnknownEmployeeReply(String targetMention) {
        return "未找到名为 `@"
                + (targetMention == null ? "" : targetMention)
                + "` 的数字员工，无法执行派活。\n"
                + formatAvailableEmployeesList();
    }

    private String formatAvailableEmployeesList() {
        List<DigitalEmployeeProfile> enabled = agentBridge.listEnabledEmployees();
        if (enabled.isEmpty()) {
            return "当前暂无已启用的数字员工。";
        }
        return "当前已启用的数字员工：\n"
                + enabled.stream()
                        .map(emp -> "- `@" + emp.employeeId() + "` (**" + emp.name() + "** - " + emp.role() + ")")
                        .collect(Collectors.joining("\n"));
    }

    private static String formatEmployeeReply(DigitalEmployeeProfile employee, String replyText) {
        String text = replyText == null ? "" : replyText.trim();
        if (employee == null) {
            return text;
        }
        String headerTag = "**[" + employee.name() + "]**";
        if (text.startsWith(headerTag) || text.startsWith("[" + employee.name() + "]")) {
            return text;
        }
        if (text.isEmpty()) {
            return headerTag;
        }
        return headerTag + "\n\n" + text;
    }

    private static String formatApprovalRequiredReply(
            DigitalEmployeeProfile employee, String replyText, List<ToolApprovalRecord> pendingApprovals) {
        StringBuilder sb = new StringBuilder();
        if (employee != null) {
            sb.append("**[").append(employee.name()).append("]** ");
        }
        sb.append("⚠️ **高危操作待您审批**\n");
        if (replyText != null && !replyText.isBlank()) {
            sb.append("\n").append(replyText.trim()).append("\n");
        }
        for (ToolApprovalRecord rec : pendingApprovals) {
            sb.append("\n- **审批单号**: `").append(rec.id()).append("`");
            sb.append("\n- **风险等级**: `").append(rec.riskLevel()).append("`");
            sb.append("\n- **调用工具**: `").append(rec.toolName()).append("`");
            String summary = summarizeToolArgs(rec.toolArgsJson());
            if (!summary.isBlank()) {
                sb.append("\n- **执行内容**: `").append(summary).append("`");
            }
            sb.append("\n");
        }
        String latestId = pendingApprovals.isEmpty()
                ? ""
                : pendingApprovals.get(pendingApprovals.size() - 1).id();
        sb.append("\n请确认是否放行：\n");
        sb.append("- 回复 `/approve` 或 `/approve ").append(latestId).append("` 同意执行\n");
        sb.append("- 回复 `/reject` 或 `/reject ").append(latestId).append(" <原因>` 拒绝执行");
        return sb.toString();
    }

    private static String formatPendingApprovalsList(List<ToolApprovalRecord> pending) {
        if (pending == null || pending.isEmpty()) {
            return "当前没有待您审批的高危工具请求。";
        }
        StringBuilder sb =
                new StringBuilder("当前待审批请求（共 ").append(pending.size()).append(" 条）：\n");
        for (ToolApprovalRecord rec : pending) {
            sb.append("\n- `")
                    .append(rec.id())
                    .append("` [")
                    .append(rec.riskLevel())
                    .append("] 工具 `")
                    .append(rec.toolName())
                    .append("`");
            String summary = summarizeToolArgs(rec.toolArgsJson());
            if (!summary.isBlank()) {
                sb.append(" -> `").append(summary).append("`");
            }
        }
        sb.append("\n\n回复 `/approve <单号>` 同意，或 `/reject <单号> <原因>` 拒绝（不填单号默认处理最近一条）。");
        return sb.toString();
    }

    private static String summarizeToolArgs(String toolArgsJson) {
        if (toolArgsJson == null || toolArgsJson.isBlank()) {
            return "";
        }
        Map<String, Object> parsed = parseMap(toolArgsJson);
        for (String key : List.of("command", "cmd", "script", "path", "url")) {
            Object v = parsed.get(key);
            if (v != null && !v.toString().isBlank()) {
                String text = v.toString().trim().replace('\n', ' ');
                return text.length() > 160 ? text.substring(0, 160) + "..." : text;
            }
        }
        String compact = toolArgsJson.trim().replace('\n', ' ');
        return compact.length() > 160 ? compact.substring(0, 160) + "..." : compact;
    }

    private record ApprovalCommandArgs(String approvalId, String note) {}

    private static ApprovalCommandArgs parseApprovalCommandArgs(String rawArg) {
        if (rawArg == null || rawArg.isBlank()) {
            return new ApprovalCommandArgs(null, "");
        }
        String trimmed = rawArg.trim();
        int spaceIdx = -1;
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                spaceIdx = i;
                break;
            }
        }
        String first = spaceIdx < 0 ? trimmed : trimmed.substring(0, spaceIdx);
        String rest = spaceIdx < 0 ? "" : trimmed.substring(spaceIdx + 1).trim();
        if (first.startsWith("apr_")) {
            return new ApprovalCommandArgs(first, rest);
        }
        return new ApprovalCommandArgs(null, trimmed);
    }

    private static void enrichInboundMetadata(Map<String, Object> targetMeta, InboundMessage message) {
        targetMeta.put("group_chat", message.groupChat());
        if (message.senderName() != null && !message.senderName().isBlank()) {
            targetMeta.put("sender_name", message.senderName());
        }
        String webhook = stringMeta(message.metadata(), "session_webhook");
        if (webhook != null && !webhook.isBlank()) {
            targetMeta.put("session_webhook", webhook);
        }
        String workspaceName = stringMeta(message.metadata(), "workspace_name");
        if (workspaceName != null && !workspaceName.isBlank()) {
            targetMeta.put("workspace_name", workspaceName);
        }
    }

    private void reply(InboundMessage inbound, String threadId, String text) {
        reply(inbound, threadId, text, List.of());
    }

    private void reply(InboundMessage inbound, String threadId, String text, List<ChannelAttachment> attachments) {
        bus.publishOutbound(new OutboundMessage(
                inbound.channelType(),
                inbound.externalChatId(),
                inbound.externalUserId(),
                inbound.messageId(),
                text,
                threadId,
                attachments,
                inbound.metadata()));
    }

    private static String stringMeta(Map<String, Object> metadata, String key) {
        if (metadata == null) {
            return null;
        }
        Object value = metadata.get(key);
        return value == null ? null : value.toString().trim();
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
}
