package com.waker.server.channel.policy;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.server.channel.bus.ChannelAttachment;
import com.waker.server.model.ModelCatalogService;
import com.waker.storage.signal.ProactiveDigestRecord;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Production {@link ChannelAgentBridge} connecting IM channels to Waker's {@link DigitalEmployeeAgentFactory},
 * {@link DigitalEmployeeRegistry}, {@link AgentStateStore} (preserving proactive digest {@code sessionId} contexts),
 * and {@link ThreadMetaRepository}.
 */
public final class WakerChannelAgentBridge implements ChannelAgentBridge {

    private static final String AGENT_STATE_KEY = "agent_state";

    private final DigitalEmployeeRegistry employeeRegistry;
    private final DigitalEmployeeAgentFactory agentFactory;
    private final ThreadMetaRepository threadMetaRepository;
    private final ProactiveDigestRepository digestRepository;
    private final AgentStateStore stateStore;
    private final ModelCatalogService modelCatalogService;

    public WakerChannelAgentBridge(
            DigitalEmployeeRegistry employeeRegistry,
            DigitalEmployeeAgentFactory agentFactory,
            ThreadMetaRepository threadMetaRepository,
            ProactiveDigestRepository digestRepository,
            AgentStateStore stateStore,
            ModelCatalogService modelCatalogService) {
        this.employeeRegistry = Objects.requireNonNull(employeeRegistry, "employeeRegistry must not be null");
        this.agentFactory = Objects.requireNonNull(agentFactory, "agentFactory must not be null");
        this.threadMetaRepository = threadMetaRepository;
        this.digestRepository = digestRepository;
        this.stateStore = stateStore;
        this.modelCatalogService = modelCatalogService;
    }

    @Override
    public String createThread(String userId, String title, String employeeId, Map<String, Object> metadata) {
        String threadId = UUID.randomUUID().toString();
        String resolvedEmployee =
                (employeeId == null || employeeId.isBlank()) ? employeeRegistry.defaultEmployeeId() : employeeId.trim();
        if (threadMetaRepository != null) {
            Instant now = Instant.now();
            String metaJson = (metadata == null || metadata.isEmpty()) ? "{}" : JsonUtils.toJson(metadata);
            threadMetaRepository.create(new ThreadMetaRecord(
                    threadId,
                    userId,
                    null,
                    title == null ? "" : title.trim(),
                    resolvedEmployee,
                    "idle",
                    0L,
                    "{}",
                    metaJson,
                    null,
                    now,
                    now));
        }
        return threadId;
    }

    @Override
    public AgentTurnResult executeTurn(
            String userId,
            String employeeId,
            String sessionId,
            String threadId,
            String prompt,
            List<ChannelAttachment> attachments) {
        String resolvedEmployeeId =
                (employeeId == null || employeeId.isBlank()) ? employeeRegistry.defaultEmployeeId() : employeeId.trim();
        DigitalEmployeeProfile profile = employeeRegistry
                .findById(resolvedEmployeeId)
                .orElseThrow(() ->
                        new WakerException(ErrorCode.NOT_FOUND, "Digital employee not found: " + resolvedEmployeeId));
        if (!profile.enabled()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Digital employee is disabled: " + profile.employeeId());
        }

        String effectiveSessionId = (sessionId == null || sessionId.isBlank())
                ? (threadId == null || threadId.isBlank() ? UUID.randomUUID().toString() : threadId.trim())
                : sessionId.trim();

        ensureProactiveSessionSeeded(userId, effectiveSessionId);

        String enrichedPrompt = enrichPromptWithAttachments(prompt, attachments);
        HarnessAgent agent = agentFactory.getOrCreateAgent(profile.employeeId());
        Msg userMsg = Msg.builder()
                .name(userId)
                .role(MsgRole.USER)
                .textContent(enrichedPrompt)
                .build();
        RuntimeContext ctx = RuntimeContext.builder()
                .sessionId(effectiveSessionId)
                .userId(userId)
                .build();

        Msg reply = LlmPriorityContext.withPriority(
                PriorityLlmLimiter.Priority.FOREGROUND, () -> agent.call(List.of(userMsg), ctx)
                        .contextWrite(LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.FOREGROUND))
                        .block());

        if (threadMetaRepository != null && threadId != null && !threadId.isBlank()) {
            threadMetaRepository.incrementMessageSeq(threadId, 2L);
        }

        String replyText = (reply == null || reply.getTextContent() == null)
                ? ""
                : reply.getTextContent().trim();
        return new AgentTurnResult(replyText, profile, List.of());
    }

    @Override
    public String defaultEmployeeId() {
        return employeeRegistry.defaultEmployeeId();
    }

    @Override
    public Optional<DigitalEmployeeProfile> findEmployee(String employeeId) {
        return employeeRegistry.findById(employeeId);
    }

    @Override
    public List<DigitalEmployeeProfile> listEnabledEmployees() {
        return employeeRegistry.findEnabled();
    }

    @Override
    public List<String> listAvailableModels() {
        if (modelCatalogService == null) {
            return List.of();
        }
        return modelCatalogService.listModels().stream()
                .map(ModelCatalogService.ModelInfo::name)
                .toList();
    }

    /**
     * Ensures that if a proactive digest seeded {@link AgentStateStore} under the anonymous slot or only in
     * {@link ProactiveDigestRepository}, the authenticated {@code (userId, sessionId)} slot inherits it before
     * invoking {@link HarnessAgent}.
     */
    private void ensureProactiveSessionSeeded(String userId, String sessionId) {
        if (stateStore == null || userId == null || userId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (stateStore.exists(userId, sessionId)) {
            return;
        }
        Optional<AgentState> anonOpt = stateStore.get(null, sessionId, AGENT_STATE_KEY, AgentState.class);
        if (anonOpt.isPresent()) {
            AgentState anon = anonOpt.get();
            AgentState userState = AgentState.builder()
                    .sessionId(sessionId)
                    .userId(userId)
                    .summary(anon.getSummary())
                    .context(anon.getContext())
                    .curIter(anon.getCurIter())
                    .build();
            stateStore.save(userId, sessionId, AGENT_STATE_KEY, userState);
            return;
        }
        if (digestRepository != null) {
            Optional<ProactiveDigestRecord> digestOpt = digestRepository.findBySessionId(sessionId);
            if (digestOpt.isPresent() && Objects.equals(userId, digestOpt.get().userId())) {
                ProactiveDigestRecord digest = digestOpt.get();
                List<Msg> context = List.of(
                        Msg.builder()
                                .name("signal-watcher")
                                .role(MsgRole.USER)
                                .textContent("[Proactive Signal Briefing] " + digest.title())
                                .build(),
                        Msg.builder()
                                .name(digest.employeeId())
                                .role(MsgRole.ASSISTANT)
                                .textContent(digest.summaryMarkdown())
                                .build());
                AgentState seeded = AgentState.builder()
                        .sessionId(sessionId)
                        .userId(userId)
                        .summary(digest.title())
                        .context(context)
                        .curIter(1)
                        .build();
                stateStore.save(userId, sessionId, AGENT_STATE_KEY, seeded);
            }
        }
    }

    private static String enrichPromptWithAttachments(String prompt, List<ChannelAttachment> attachments) {
        StringBuilder enriched = new StringBuilder(prompt == null ? "" : prompt);
        if (attachments != null && !attachments.isEmpty()) {
            enriched.append("\n\n[Attachments]");
            for (ChannelAttachment att : attachments) {
                if (att.isFailed()) {
                    enriched.append("\n- ")
                            .append(att.fileName())
                            .append(" (failed: ")
                            .append(att.failedReason())
                            .append(")");
                } else {
                    enriched.append("\n- ").append(att.virtualPath() != null ? att.virtualPath() : att.fileName());
                }
            }
        }
        return enriched.toString();
    }
}
