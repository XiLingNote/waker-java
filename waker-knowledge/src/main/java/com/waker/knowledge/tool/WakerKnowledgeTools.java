package com.waker.knowledge.tool;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.trace.TraceContext;
import com.waker.knowledge.memory.DeerMemService;
import com.waker.knowledge.memory.FactEvictionScorer;
import com.waker.knowledge.rag.CompositeKnowledgeGateway;
import com.waker.knowledge.rag.KnowledgeContracts;
import com.waker.knowledge.rag.KnowledgeSourceFormatter;
import com.waker.storage.memory.MemoryRecord;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.springframework.lang.Nullable;

/**
 * Layer 5: AgentScope {@link Tool}-annotated adapter exposing enterprise knowledge retrieval
 * and DeerMem long-term memory tools ({@code knowledge_search}, {@code memory_search},
 * {@code memory_save}, {@code memory_promote}) for registration into {@link io.agentscope.core.tool.Toolkit}.
 */
public class WakerKnowledgeTools {

    private final CompositeKnowledgeGateway knowledgeGateway;
    private final DeerMemService deerMemService;

    @Nullable
    private final String boundUserId;

    @Nullable
    private final String boundAgentName;

    @Nullable
    private final String boundProjectId;

    @Nullable
    private final List<String> boundAllowedCorpusIds;

    @Nullable
    private final Set<String> boundLayerFilter;

    @Nullable
    private final Consumer<List<KnowledgeContracts.KnowledgeSource>> sourceArtifactSink;

    public WakerKnowledgeTools(CompositeKnowledgeGateway knowledgeGateway, DeerMemService deerMemService) {
        this(knowledgeGateway, deerMemService, null, null, null, null, null, null);
    }

    public WakerKnowledgeTools(
            CompositeKnowledgeGateway knowledgeGateway,
            DeerMemService deerMemService,
            @Nullable String boundUserId,
            @Nullable String boundAgentName,
            @Nullable String boundProjectId,
            @Nullable List<String> boundAllowedCorpusIds,
            @Nullable Set<String> boundLayerFilter,
            @Nullable Consumer<List<KnowledgeContracts.KnowledgeSource>> sourceArtifactSink) {
        this.knowledgeGateway = Objects.requireNonNull(knowledgeGateway, "knowledgeGateway must not be null");
        this.deerMemService = Objects.requireNonNull(deerMemService, "deerMemService must not be null");
        this.boundUserId = normalizeNullable(boundUserId);
        this.boundAgentName = normalizeNullable(boundAgentName);
        this.boundProjectId = normalizeNullable(boundProjectId);
        this.boundAllowedCorpusIds = boundAllowedCorpusIds == null ? null : List.copyOf(boundAllowedCorpusIds);
        this.boundLayerFilter = boundLayerFilter == null ? null : Set.copyOf(boundLayerFilter);
        this.sourceArtifactSink = sourceArtifactSink;
    }

    @Tool(
            name = "knowledge_search",
            description =
                    "Search the 5-layer enterprise knowledge base (Project docs, RAGFlow, LightRAG) with automatic scope and redaction guardrails.",
            readOnly = true)
    public ToolResultBlock knowledgeSearch(
            @ToolParam(name = "query", description = "Natural-language search query.") String query,
            @ToolParam(
                            name = "userId",
                            required = false,
                            description = "Owner user ID. Optional when bound by session context.")
                    String userId,
            @ToolParam(name = "projectId", required = false, description = "Optional project ID scope.")
                    String projectId,
            @ToolParam(
                            name = "corpusIds",
                            required = false,
                            description = "Optional list of authorized dataset/corpus IDs to restrict retrieval.")
                    List<String> corpusIds,
            @ToolParam(
                            name = "layers",
                            required = false,
                            description = "Optional layer filter (e.g. project_document, ragflow, lightrag).")
                    List<String> layers,
            @ToolParam(name = "topK", required = false, description = "Maximum hits to return (1..50, default 5).")
                    Integer topK,
            @Nullable RuntimeContext runtimeContext) {
        String effectiveUserId = resolveUserId(userId, runtimeContext);
        String callerUserId = resolveAuthoritativeUserId(runtimeContext, effectiveUserId);
        String effectiveProjectId = resolveProjectId(projectId, runtimeContext);
        List<String> effectiveCorpora = (corpusIds != null && !corpusIds.isEmpty())
                ? corpusIds
                : (boundAllowedCorpusIds != null ? boundAllowedCorpusIds : List.of());
        Set<String> effectiveLayers = resolveLayers(layers);
        int k = (topK == null) ? 5 : topK;

        KnowledgeContracts.ScopeMode mode =
                effectiveCorpora.isEmpty() ? KnowledgeContracts.ScopeMode.ALL : KnowledgeContracts.ScopeMode.SELECTED;
        KnowledgeContracts.KnowledgeScope scope = new KnowledgeContracts.KnowledgeScope(
                effectiveUserId,
                callerUserId,
                effectiveProjectId,
                null,
                effectiveCorpora,
                Map.of(),
                effectiveLayers,
                mode);

        KnowledgeContracts.RetrievalResult result =
                knowledgeGateway.retrieve(KnowledgeContracts.KnowledgeQuery.of(query, k, scope), boundAllowedCorpusIds);

        if (sourceArtifactSink != null && !result.sources().isEmpty()) {
            sourceArtifactSink.accept(result.sources());
        }
        return ToolResultBlock.text(result.formattedContext());
    }

    @Tool(
            name = "memory_search",
            description =
                    "Search DeerMem long-term memories (global/agent and optional project scope) ranked by half-life decay score and relevance.",
            readOnly = true)
    public Map<String, Object> memorySearch(
            @ToolParam(
                            name = "userId",
                            required = false,
                            description = "Owner user ID. Optional when bound by session context.")
                    String userId,
            @ToolParam(name = "query", required = false, description = "Optional keyword or topic filter.")
                    String query,
            @ToolParam(name = "agentName", required = false, description = "Optional agent persona name.")
                    String agentName,
            @ToolParam(name = "projectId", required = false, description = "Optional project ID scope.")
                    String projectId,
            @ToolParam(name = "topK", required = false, description = "Maximum memories to return (default 10).")
                    Integer topK,
            @Nullable RuntimeContext runtimeContext) {
        String effectiveUserId = resolveUserId(userId, runtimeContext);
        enforceBoundUserMatch(effectiveUserId, runtimeContext);
        String effectiveAgent = resolveOptional(agentName, boundAgentName);
        String effectiveProject = resolveProjectId(projectId, runtimeContext);
        int k = (topK == null || topK <= 0) ? 10 : Math.min(topK, 50);

        List<MemoryRecord> records =
                deerMemService.searchMemories(effectiveUserId, effectiveAgent, effectiveProject, query, k, true);
        Instant now = Instant.now();
        List<Map<String, Object>> payload = records.stream()
                .map(r -> toMemoryMap(r, FactEvictionScorer.score(r, now)))
                .toList();
        return Map.of("memories", payload, "count", payload.size());
    }

    @Tool(
            name = "memory_save",
            description = "Persist a durable fact or preference into DeerMem global/agent or project long-term memory.",
            readOnly = false)
    public Map<String, Object> memorySave(
            @ToolParam(
                            name = "userId",
                            required = false,
                            description = "Owner user ID. Optional when bound by session context.")
                    String userId,
            @ToolParam(name = "factText", description = "Concise, durable fact or preference to remember.")
                    String factText,
            @ToolParam(name = "agentName", required = false, description = "Agent name for global memory isolation.")
                    String agentName,
            @ToolParam(
                            name = "projectId",
                            required = false,
                            description =
                                    "If specified, saves directly as ProjectMemory; otherwise saves as global memory.")
                    String projectId,
            @ToolParam(name = "confidence", required = false, description = "Confidence score in [0.1, 1.0].")
                    Double confidence,
            @ToolParam(name = "correctionBoost", required = false, description = "Optional correction boost weight.")
                    Double correctionBoost,
            @Nullable RuntimeContext runtimeContext) {
        String effectiveUserId = resolveUserId(userId, runtimeContext);
        enforceBoundUserMatch(effectiveUserId, runtimeContext);
        String effectiveAgent = resolveOptional(agentName, boundAgentName);
        String explicitProject = normalizeNullable(projectId);
        double conf = confidence == null ? 0.85 : confidence;
        double boost = correctionBoost == null ? 0.0 : correctionBoost;

        MemoryRecord saved = explicitProject != null
                ? deerMemService.addProjectMemory(effectiveUserId, explicitProject, factText, conf, boost)
                : deerMemService.addGlobalMemory(effectiveUserId, effectiveAgent, factText, conf, boost);

        return toMemoryMap(saved, FactEvictionScorer.score(saved, Instant.now()));
    }

    @Tool(
            name = "memory_promote",
            description =
                    "Promote a verified or frequently accessed global memory into a target project's ProjectMemory.",
            readOnly = false)
    public Map<String, Object> memoryPromote(
            @ToolParam(
                            name = "userId",
                            required = false,
                            description = "Owner user ID. Optional when bound by session context.")
                    String userId,
            @ToolParam(name = "memoryId", description = "ID of the global memory fact to promote.") String memoryId,
            @ToolParam(
                            name = "projectId",
                            required = false,
                            description = "Target project ID. Optional when bound by session context.")
                    String projectId,
            @Nullable RuntimeContext runtimeContext) {
        String effectiveUserId = resolveUserId(userId, runtimeContext);
        enforceBoundUserMatch(effectiveUserId, runtimeContext);
        String effectiveProject = resolveProjectId(projectId, runtimeContext);
        if (effectiveProject == null || effectiveProject.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "projectId must not be blank");
        }
        MemoryRecord promoted = deerMemService.promoteToProjectMemory(effectiveUserId, memoryId, effectiveProject);
        return toMemoryMap(promoted, FactEvictionScorer.score(promoted, Instant.now()));
    }

    private String resolveUserId(@Nullable String requestedUserId, @Nullable RuntimeContext runtimeContext) {
        String cleanRequested = normalizeNullable(requestedUserId);
        if (cleanRequested != null) {
            return cleanRequested;
        }
        if (boundUserId != null) {
            return boundUserId;
        }
        String ctxUserId = extractContextUserId(runtimeContext);
        if (ctxUserId != null) {
            return ctxUserId;
        }
        throw new WakerException(ErrorCode.INVALID_ARGUMENT, "userId must not be blank");
    }

    private String resolveAuthoritativeUserId(@Nullable RuntimeContext runtimeContext, String fallbackUserId) {
        if (boundUserId != null) {
            return boundUserId;
        }
        String ctxUserId = extractContextUserId(runtimeContext);
        return ctxUserId != null ? ctxUserId : fallbackUserId;
    }

    private void enforceBoundUserMatch(String effectiveUserId, @Nullable RuntimeContext runtimeContext) {
        String authoritative = boundUserId != null ? boundUserId : extractContextUserId(runtimeContext);
        if (authoritative != null && !Objects.equals(authoritative, effectiveUserId)) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Cross-user memory tool access denied");
        }
    }

    @Nullable
    private String resolveProjectId(@Nullable String requestedProjectId, @Nullable RuntimeContext runtimeContext) {
        String explicit = resolveOptional(requestedProjectId, boundProjectId);
        if (explicit != null) {
            return explicit;
        }
        if (runtimeContext != null) {
            Object raw = runtimeContext.get("projectId");
            if (raw != null) {
                return normalizeNullable(String.valueOf(raw));
            }
        }
        return null;
    }

    @Nullable
    private static String extractContextUserId(@Nullable RuntimeContext runtimeContext) {
        if (runtimeContext != null) {
            String fromRuntime = normalizeNullable(runtimeContext.getUserId());
            if (fromRuntime != null && !"system".equalsIgnoreCase(fromRuntime)) {
                return fromRuntime;
            }
        }
        String fromTrace = normalizeNullable(TraceContext.current().userId());
        if (fromTrace != null && !"system".equalsIgnoreCase(fromTrace)) {
            return fromTrace;
        }
        return null;
    }

    @Nullable
    private static String resolveOptional(@Nullable String requested, @Nullable String bound) {
        String cleanRequested = normalizeNullable(requested);
        return cleanRequested != null ? cleanRequested : bound;
    }

    private Set<String> resolveLayers(@Nullable List<String> layers) {
        if (layers == null || layers.isEmpty()) {
            return boundLayerFilter != null ? boundLayerFilter : Set.of();
        }
        Set<String> requested = new LinkedHashSet<>(layers);
        if (boundLayerFilter != null && !boundLayerFilter.isEmpty()) {
            requested.retainAll(boundLayerFilter);
        }
        return Set.copyOf(requested);
    }

    private static Map<String, Object> toMemoryMap(MemoryRecord record, double decayScore) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", record.id());
        map.put("scope", record.scope());
        map.put("agentName", record.agentName());
        if (record.projectId() != null) {
            map.put("projectId", record.projectId());
        }
        map.put("factText", KnowledgeSourceFormatter.sanitizeText(record.factText(), List.of()));
        map.put("confidence", record.confidence());
        map.put("correctionBoost", record.correctionBoost());
        map.put("halfLifeDays", record.halfLifeDays());
        map.put("score", decayScore);
        return map;
    }

    @Nullable
    private static String normalizeNullable(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
