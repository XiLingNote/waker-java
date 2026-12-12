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
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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

    public static final String CTX_KEY_KNOWLEDGE_SCOPE_MODE = "knowledgeScopeMode";
    public static final String CTX_KEY_KNOWLEDGE_DATASET_IDS = "knowledgeDatasetIds";
    public static final String CTX_KEY_KNOWLEDGE_PROJECT_IDS = "knowledgeProjectIds";
    public static final String CTX_KEY_KNOWLEDGE_SCOPE = "knowledgeScope";

    private static final Set<String> EXTERNAL_KNOWLEDGE_LAYERS = Set.of("ragflow", "lightrag", "custom");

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
        int k = (topK == null) ? 5 : topK;

        RuntimeKnowledgeScope runtimeScope = resolveRuntimeKnowledgeScope(runtimeContext);
        if (runtimeScope.mode() == KnowledgeContracts.ScopeMode.DISABLED) {
            return ToolResultBlock.text("Knowledge retrieval is disabled for this conversation.");
        }

        if (runtimeScope.mode() == KnowledgeContracts.ScopeMode.SELECTED) {
            return executeSelectedScopeSearch(
                    query,
                    effectiveUserId,
                    callerUserId,
                    projectId,
                    corpusIds,
                    layers,
                    k,
                    runtimeScope);
        }

        String effectiveProjectId = resolveProjectId(projectId, runtimeContext);
        List<String> effectiveCorpora = (corpusIds != null && !corpusIds.isEmpty())
                ? corpusIds
                : (boundAllowedCorpusIds != null ? boundAllowedCorpusIds : List.of());
        Set<String> effectiveLayers = resolveLayers(layers);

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

    private ToolResultBlock executeSelectedScopeSearch(
            String query,
            String effectiveUserId,
            String callerUserId,
            @Nullable String requestedProjectId,
            @Nullable List<String> requestedCorpusIds,
            @Nullable List<String> requestedLayers,
            int topK,
            RuntimeKnowledgeScope runtimeScope) {
        List<String> selectedProjects = runtimeScope.projectIds();
        List<String> selectedDatasets = runtimeScope.datasetIds();
        if (selectedProjects.isEmpty() && selectedDatasets.isEmpty()) {
            return ToolResultBlock.text("No knowledge sources are selected for this conversation.");
        }

        Set<String> baseLayers = resolveLayers(requestedLayers);
        String cleanRequestedProject = normalizeNullable(requestedProjectId);
        List<KnowledgeContracts.RetrievalResult> partialResults = new ArrayList<>();

        if (!selectedProjects.isEmpty() && layerAllows(baseLayers, "project_document")) {
            List<String> targetProjects;
            if (cleanRequestedProject != null) {
                targetProjects = selectedProjects.contains(cleanRequestedProject)
                        ? List.of(cleanRequestedProject)
                        : List.of();
            } else {
                targetProjects = selectedProjects;
            }
            if (!targetProjects.isEmpty()) {
                String singleProject = targetProjects.size() == 1 ? targetProjects.get(0) : null;
                Map<String, Object> meta =
                        targetProjects.size() > 1 ? Map.of("selected_project_ids", targetProjects) : Map.of();
                KnowledgeContracts.KnowledgeScope projScope = new KnowledgeContracts.KnowledgeScope(
                        effectiveUserId,
                        callerUserId,
                        singleProject,
                        null,
                        List.of(),
                        Map.of(),
                        Set.of("project_document"),
                        KnowledgeContracts.ScopeMode.ALL);
                KnowledgeContracts.KnowledgeQuery projQuery =
                        new KnowledgeContracts.KnowledgeQuery(query, topK, projScope, "hybrid", meta);
                partialResults.add(knowledgeGateway.retrieve(projQuery, boundAllowedCorpusIds));
            }
        }

        if (!selectedDatasets.isEmpty()) {
            List<String> effectiveDatasets = intersectAllowlists(selectedDatasets, requestedCorpusIds);
            if (boundAllowedCorpusIds != null && !boundAllowedCorpusIds.isEmpty()) {
                effectiveDatasets = intersectAllowlists(effectiveDatasets, boundAllowedCorpusIds);
            }
            Set<String> externalLayers = resolveExternalLayers(baseLayers);
            if (!effectiveDatasets.isEmpty() && !externalLayers.isEmpty()) {
                KnowledgeContracts.KnowledgeScope extScope = new KnowledgeContracts.KnowledgeScope(
                        effectiveUserId,
                        callerUserId,
                        null,
                        null,
                        effectiveDatasets,
                        Map.of(),
                        externalLayers,
                        KnowledgeContracts.ScopeMode.SELECTED);
                partialResults.add(knowledgeGateway.retrieve(
                        KnowledgeContracts.KnowledgeQuery.of(query, topK, extScope), boundAllowedCorpusIds));
            }
        }

        if (partialResults.isEmpty()) {
            return ToolResultBlock.text("No relevant knowledge found within the selected scope.");
        }
        if (partialResults.size() == 1) {
            KnowledgeContracts.RetrievalResult single = partialResults.get(0);
            if (sourceArtifactSink != null && !single.sources().isEmpty()) {
                sourceArtifactSink.accept(single.sources());
            }
            return ToolResultBlock.text(single.formattedContext());
        }

        List<KnowledgeContracts.KnowledgeSource> mergedSources = new ArrayList<>();
        Set<String> seenSourceKeys = new LinkedHashSet<>();
        StringBuilder mergedText = new StringBuilder();
        for (KnowledgeContracts.RetrievalResult part : partialResults) {
            for (KnowledgeContracts.KnowledgeSource src : part.sources()) {
                String key = (src.providerName() == null ? "" : src.providerName())
                        + "::"
                        + (src.corpusId() == null ? "" : src.corpusId())
                        + "::"
                        + (src.documentId() == null ? "" : src.documentId())
                        + "::"
                        + (src.title() == null ? "" : src.title());
                if (seenSourceKeys.add(key)) {
                    mergedSources.add(src);
                }
            }
            if (!part.hits().isEmpty()
                    && part.formattedContext() != null
                    && !part.formattedContext().isBlank()) {
                if (!mergedText.isEmpty()) {
                    mergedText.append("\n\n");
                }
                mergedText.append(part.formattedContext().trim());
            }
        }
        if (sourceArtifactSink != null && !mergedSources.isEmpty()) {
            sourceArtifactSink.accept(List.copyOf(mergedSources));
        }
        if (mergedText.isEmpty()) {
            return ToolResultBlock.text("No relevant knowledge found within the selected scope.");
        }
        return ToolResultBlock.text(mergedText.toString());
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

    private static RuntimeKnowledgeScope resolveRuntimeKnowledgeScope(@Nullable RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return RuntimeKnowledgeScope.ALL;
        }
        String modeRaw = normalizeNullable(asString(runtimeContext.get(CTX_KEY_KNOWLEDGE_SCOPE_MODE)));
        List<String> datasetIds = extractStringList(runtimeContext.get(CTX_KEY_KNOWLEDGE_DATASET_IDS));
        List<String> projectIds = extractStringList(runtimeContext.get(CTX_KEY_KNOWLEDGE_PROJECT_IDS));

        Object rawMap = runtimeContext.get(CTX_KEY_KNOWLEDGE_SCOPE);
        if (rawMap instanceof Map<?, ?> scopeMap) {
            if (modeRaw == null) {
                modeRaw = normalizeNullable(asString(scopeMap.get("mode")));
            }
            if (datasetIds.isEmpty()) {
                Object ds = scopeMap.containsKey("datasetIds")
                        ? scopeMap.get("datasetIds")
                        : scopeMap.get("dataset_ids");
                datasetIds = extractStringList(ds);
            }
            if (projectIds.isEmpty()) {
                Object ps = scopeMap.containsKey("projectIds")
                        ? scopeMap.get("projectIds")
                        : scopeMap.get("project_ids");
                projectIds = extractStringList(ps);
            }
        }

        if (modeRaw == null) {
            return RuntimeKnowledgeScope.ALL;
        }
        try {
            KnowledgeContracts.ScopeMode parsedMode = KnowledgeContracts.ScopeMode.parse(modeRaw);
            return new RuntimeKnowledgeScope(parsedMode, datasetIds, projectIds);
        } catch (IllegalArgumentException ex) {
            return RuntimeKnowledgeScope.ALL;
        }
    }

    private static boolean layerAllows(Set<String> baseLayers, String layer) {
        return baseLayers.isEmpty() || baseLayers.contains(layer.toLowerCase(Locale.ROOT));
    }

    private static Set<String> resolveExternalLayers(Set<String> baseLayers) {
        if (baseLayers.isEmpty()) {
            return EXTERNAL_KNOWLEDGE_LAYERS;
        }
        Set<String> filtered = new LinkedHashSet<>();
        for (String layer : baseLayers) {
            if (!"project_document".equals(layer)) {
                filtered.add(layer);
            }
        }
        return Set.copyOf(filtered);
    }

    private static List<String> intersectAllowlists(List<String> allowed, @Nullable List<String> requested) {
        if (allowed == null || allowed.isEmpty()) {
            return List.of();
        }
        if (requested == null || requested.isEmpty()) {
            return allowed;
        }
        Set<String> requestedSet = new LinkedHashSet<>();
        for (String item : requested) {
            String clean = normalizeNullable(item);
            if (clean != null) {
                requestedSet.add(clean);
            }
        }
        if (requestedSet.isEmpty()) {
            return allowed;
        }
        List<String> result = new ArrayList<>();
        for (String item : allowed) {
            if (requestedSet.contains(item)) {
                result.add(item);
            }
        }
        return List.copyOf(result);
    }

    private static List<String> extractStringList(@Nullable Object raw) {
        if (raw == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                String clean = normalizeNullable(asString(item));
                if (clean != null) {
                    out.add(clean);
                }
            }
        } else if (raw instanceof String s) {
            String clean = normalizeNullable(s);
            if (clean != null) {
                out.add(clean);
            }
        }
        return List.copyOf(out);
    }

    @Nullable
    private static String asString(@Nullable Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private record RuntimeKnowledgeScope(
            KnowledgeContracts.ScopeMode mode, List<String> datasetIds, List<String> projectIds) {
        static final RuntimeKnowledgeScope ALL =
                new RuntimeKnowledgeScope(KnowledgeContracts.ScopeMode.ALL, List.of(), List.of());
    }
}
