package com.waker.knowledge.rag;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.lang.Nullable;

/**
 * Layer 1: Strict knowledge scope & query guardrail validator.
 *
 * <p>Enforces non-blank {@code userId}, cross-user and cross-project isolation,
 * corpus allowlist constraints, query length & topK bounds, and strips untrusted UI display fields.
 */
public final class KnowledgeScopeValidator {

    public static final int SUPPORTED_VERSION = 1;
    public static final int MAX_SCOPE_BYTES = 64 * 1024;
    public static final int MAX_CORPUS_IDS = 100;
    public static final int MAX_DOCUMENT_IDS = 1000;
    public static final int MAX_ID_LENGTH = 256;
    public static final int DEFAULT_MAX_QUERY_LENGTH = 4096;
    public static final int DEFAULT_MAX_TOP_K = 50;

    @Nullable
    private final ProjectRepository projectRepository;

    private final Set<String> configuredCorpusAllowlist;
    private final boolean strictCorpusAllowlist;
    private final int maxQueryLength;
    private final int maxTopK;

    public KnowledgeScopeValidator() {
        this(null, Set.of(), false, DEFAULT_MAX_QUERY_LENGTH, DEFAULT_MAX_TOP_K);
    }

    public KnowledgeScopeValidator(@Nullable ProjectRepository projectRepository) {
        this(projectRepository, Set.of(), false, DEFAULT_MAX_QUERY_LENGTH, DEFAULT_MAX_TOP_K);
    }

    public KnowledgeScopeValidator(
            @Nullable ProjectRepository projectRepository,
            Collection<String> configuredCorpusAllowlist,
            boolean strictCorpusAllowlist,
            int maxQueryLength,
            int maxTopK) {
        this.projectRepository = projectRepository;
        this.configuredCorpusAllowlist = normalizeIdSet(configuredCorpusAllowlist);
        this.strictCorpusAllowlist = strictCorpusAllowlist;
        this.maxQueryLength = maxQueryLength > 0 ? maxQueryLength : DEFAULT_MAX_QUERY_LENGTH;
        this.maxTopK = maxTopK > 0 ? maxTopK : DEFAULT_MAX_TOP_K;
    }

    public record DocumentFilter(
            @JsonProperty("dataset_id") String datasetId, @JsonProperty("document_ids") List<String> documentIds) {}

    public record RawKnowledgeScope(
            Integer version,
            String mode,
            @JsonProperty("dataset_ids") List<String> datasetIds,
            @JsonProperty("document_filters") List<DocumentFilter> documentFilters,
            Map<String, Object> display,
            @JsonProperty("display_datasets") Object displayDatasets,
            @JsonProperty("display_documents") Object displayDocuments) {}

    /**
     * Validates a raw frontend-provided scope payload and projects it into a clean execution scope,
     * stripping untrusted {@code display*} fields.
     */
    public KnowledgeContracts.KnowledgeScope validateAndSanitizeRaw(
            String userId, String authenticatedUserId, String projectId, String workspaceId, RawKnowledgeScope raw) {
        if (raw == null) {
            return validateScope(
                    new KnowledgeContracts.KnowledgeScope(
                            userId,
                            authenticatedUserId,
                            projectId,
                            workspaceId,
                            List.of(),
                            Map.of(),
                            Set.of(),
                            KnowledgeContracts.ScopeMode.ALL),
                    null);
        }
        byte[] serialized = JsonUtils.toJson(raw).getBytes(StandardCharsets.UTF_8);
        if (serialized.length > MAX_SCOPE_BYTES) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "knowledge_scope exceeds maximum size of 64KB");
        }
        if (raw.version() == null || raw.version() != SUPPORTED_VERSION) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "knowledge_scope.version must be 1");
        }
        KnowledgeContracts.ScopeMode mode = parseMode(raw.mode());
        List<String> datasets = stableUniqueIds(raw.datasetIds(), MAX_CORPUS_IDS, "dataset_ids");
        List<DocumentFilter> filters = raw.documentFilters() == null ? List.of() : raw.documentFilters();

        if (mode == KnowledgeContracts.ScopeMode.ALL || mode == KnowledgeContracts.ScopeMode.DISABLED) {
            if (!datasets.isEmpty() || !filters.isEmpty()) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT,
                        mode.name().toLowerCase(Locale.ROOT) + " scope must not contain selections");
            }
            return validateScope(
                    new KnowledgeContracts.KnowledgeScope(
                            userId, authenticatedUserId, projectId, workspaceId, List.of(), Map.of(), Set.of(), mode),
                    null);
        }

        if (datasets.isEmpty()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "selected knowledge_scope requires at least one dataset_id");
        }
        if (filters.size() > MAX_CORPUS_IDS) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "document_filters exceeds maximum of 100 entries");
        }
        Set<String> allowedDatasets = Set.copyOf(datasets);
        Map<String, List<String>> filterMap = new LinkedHashMap<>();
        int totalDocs = 0;
        for (DocumentFilter filter : filters) {
            if (filter == null) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "document_filters must not contain null");
            }
            String dsId = cleanId(filter.datasetId(), "dataset_id");
            if (!allowedDatasets.contains(dsId)) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT,
                        "document_filter references dataset_id not in dataset_ids: " + dsId);
            }
            if (filterMap.containsKey(dsId)) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Duplicate document_filter for dataset_id: " + dsId);
            }
            List<String> docIds = stableUniqueIds(filter.documentIds(), MAX_DOCUMENT_IDS, "document_ids");
            if (docIds.isEmpty()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "document_filter.document_ids must not be empty");
            }
            totalDocs += docIds.size();
            if (totalDocs > MAX_DOCUMENT_IDS) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Total document_ids across filters exceeds maximum of 1000");
            }
            filterMap.put(dsId, docIds);
        }

        // display, displayDatasets, displayDocuments are intentionally stripped.
        return validateScope(
                new KnowledgeContracts.KnowledgeScope(
                        userId,
                        authenticatedUserId,
                        projectId,
                        workspaceId,
                        datasets,
                        filterMap,
                        Set.of(),
                        KnowledgeContracts.ScopeMode.SELECTED),
                null);
    }

    public KnowledgeContracts.KnowledgeQuery validate(KnowledgeContracts.KnowledgeQuery query) {
        return validate(query, null);
    }

    public KnowledgeContracts.KnowledgeQuery validate(
            KnowledgeContracts.KnowledgeQuery query, @Nullable Collection<String> callerCorpusAllowlist) {
        if (query == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "knowledge query must not be null");
        }
        String text = query.query() == null ? "" : query.query().trim();
        if (text.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "query must not be blank");
        }
        if (text.length() > maxQueryLength) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "query length exceeds maximum guardrail of " + maxQueryLength);
        }
        if (query.topK() < 1 || query.topK() > maxTopK) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "topK must be between 1 and " + maxTopK + ", got: " + query.topK());
        }
        KnowledgeContracts.KnowledgeScope validatedScope = validateScope(query.scope(), callerCorpusAllowlist);
        return new KnowledgeContracts.KnowledgeQuery(
                text, query.topK(), validatedScope, query.lightRagMode(), query.metadata());
    }

    public KnowledgeContracts.KnowledgeScope validateScope(
            KnowledgeContracts.KnowledgeScope scope, @Nullable Collection<String> callerCorpusAllowlist) {
        if (scope == null || scope.userId() == null || scope.userId().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "scope.userId must not be blank");
        }
        String userId = cleanId(scope.userId(), "userId");
        String authenticatedUserId = scope.authenticatedUserId() == null
                ? null
                : cleanId(scope.authenticatedUserId(), "authenticatedUserId");

        if (authenticatedUserId != null && !Objects.equals(authenticatedUserId, userId)) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Cross-user knowledge access denied for userId=" + userId);
        }

        String projectId = scope.projectId() == null ? null : cleanId(scope.projectId(), "projectId");
        String workspaceId = scope.workspaceId() == null ? null : cleanId(scope.workspaceId(), "workspaceId");

        if (projectId != null && projectRepository != null) {
            ProjectRecord project = projectRepository
                    .findById(projectId)
                    .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Project not found: " + projectId));
            if (!Objects.equals(userId, project.userId())) {
                throw new WakerException(
                        ErrorCode.FORBIDDEN, "Cross-project knowledge access denied for projectId=" + projectId);
            }
        }

        List<String> validatedCorpusIds = stableUniqueIds(scope.allowedCorpusIds(), MAX_CORPUS_IDS, "allowedCorpusIds");
        validateDocumentFilterMap(scope.documentFiltersByCorpus(), validatedCorpusIds, scope.mode());
        Set<String> validatedLayers = validateLayers(scope.layerFilter());

        if (scope.mode() == KnowledgeContracts.ScopeMode.DISABLED) {
            return new KnowledgeContracts.KnowledgeScope(
                    userId,
                    authenticatedUserId,
                    projectId,
                    workspaceId,
                    List.of(),
                    Map.of(),
                    validatedLayers,
                    KnowledgeContracts.ScopeMode.DISABLED);
        }

        validateCorpusAllowlist(validatedCorpusIds, callerCorpusAllowlist);

        KnowledgeContracts.ScopeMode effectiveMode = scope.mode();
        if (effectiveMode == KnowledgeContracts.ScopeMode.ALL && !validatedCorpusIds.isEmpty()) {
            effectiveMode = KnowledgeContracts.ScopeMode.SELECTED;
        }

        return new KnowledgeContracts.KnowledgeScope(
                userId,
                authenticatedUserId,
                projectId,
                workspaceId,
                validatedCorpusIds,
                scope.documentFiltersByCorpus(),
                validatedLayers,
                effectiveMode);
    }

    /**
     * Defensive post-retrieval filter ensuring upstream provider bugs cannot leak cross-user,
     * cross-project, or out-of-allowlist hits.
     */
    public List<KnowledgeContracts.RetrievalHit> filterAuthorizedHits(
            List<KnowledgeContracts.RetrievalHit> hits, KnowledgeContracts.KnowledgeScope scope) {
        if (hits == null || hits.isEmpty() || scope == null || scope.isDisabled()) {
            return List.of();
        }
        Set<String> allowedCorpora =
                scope.allowedCorpusIds().isEmpty() ? Set.of() : Set.copyOf(scope.allowedCorpusIds());
        List<KnowledgeContracts.RetrievalHit> safeHits = new ArrayList<>(hits.size());
        for (KnowledgeContracts.RetrievalHit hit : hits) {
            if (hit == null) {
                continue;
            }
            Object metaUser = hit.metadata().get("user_id");
            if (metaUser != null && !Objects.equals(scope.userId(), String.valueOf(metaUser))) {
                continue;
            }
            Object metaProject = hit.metadata().get("project_id");
            if (scope.projectId() != null
                    && metaProject != null
                    && !Objects.equals(scope.projectId(), String.valueOf(metaProject))) {
                continue;
            }
            if (!allowedCorpora.isEmpty()
                    && hit.corpusId() != null
                    && !hit.corpusId().isBlank()) {
                if (!allowedCorpora.contains(hit.corpusId())) {
                    continue;
                }
            }
            if (!scope.documentFiltersByCorpus().isEmpty()
                    && hit.corpusId() != null
                    && scope.documentFiltersByCorpus().containsKey(hit.corpusId())) {
                List<String> allowedDocs = scope.documentFiltersByCorpus().get(hit.corpusId());
                if (allowedDocs != null
                        && !allowedDocs.isEmpty()
                        && hit.documentId() != null
                        && !allowedDocs.contains(hit.documentId())) {
                    continue;
                }
            }
            safeHits.add(hit);
        }
        return List.copyOf(safeHits);
    }

    private void validateCorpusAllowlist(
            List<String> requestedCorpora, @Nullable Collection<String> callerCorpusAllowlist) {
        Set<String> effectiveAllowlist = new LinkedHashSet<>();
        boolean hasAllowlist = false;

        if (!configuredCorpusAllowlist.isEmpty()) {
            effectiveAllowlist.addAll(configuredCorpusAllowlist);
            hasAllowlist = true;
        }
        if (callerCorpusAllowlist != null) {
            Set<String> callerSet = normalizeIdSet(callerCorpusAllowlist);
            if (hasAllowlist) {
                effectiveAllowlist.retainAll(callerSet);
            } else {
                effectiveAllowlist.addAll(callerSet);
                hasAllowlist = true;
            }
        }

        if (strictCorpusAllowlist && !hasAllowlist) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN, "Strict corpus allowlist is enabled but no authorized corpora are configured");
        }
        if (strictCorpusAllowlist && requestedCorpora.isEmpty() && effectiveAllowlist.isEmpty()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "No authorized corpus available for knowledge retrieval");
        }
        if (hasAllowlist) {
            for (String corpusId : requestedCorpora) {
                if (!effectiveAllowlist.contains(corpusId)) {
                    throw new WakerException(ErrorCode.FORBIDDEN, "Corpus is not in authorized allowlist: " + corpusId);
                }
            }
            if (strictCorpusAllowlist && effectiveAllowlist.isEmpty()) {
                throw new WakerException(ErrorCode.FORBIDDEN, "Authorized corpus allowlist is empty");
            }
        }
    }

    private static void validateDocumentFilterMap(
            Map<String, List<String>> filterMap, List<String> allowedCorpusIds, KnowledgeContracts.ScopeMode mode) {
        if (filterMap == null || filterMap.isEmpty()) {
            return;
        }
        if (mode == KnowledgeContracts.ScopeMode.DISABLED) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "disabled scope must not contain document filters");
        }
        if (filterMap.size() > MAX_CORPUS_IDS) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "documentFiltersByCorpus exceeds maximum of " + MAX_CORPUS_IDS);
        }
        Set<String> corpusSet = Set.copyOf(allowedCorpusIds);
        int totalDocs = 0;
        for (Map.Entry<String, List<String>> entry : filterMap.entrySet()) {
            String corpusId = cleanId(entry.getKey(), "corpusId");
            if (!corpusSet.isEmpty() && !corpusSet.contains(corpusId)) {
                throw new WakerException(
                        ErrorCode.FORBIDDEN, "document filter references unauthorized corpusId: " + corpusId);
            }
            List<String> docIds = stableUniqueIds(entry.getValue(), MAX_DOCUMENT_IDS, "documentIds");
            totalDocs += docIds.size();
            if (totalDocs > MAX_DOCUMENT_IDS) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Total document IDs exceed maximum of " + MAX_DOCUMENT_IDS);
            }
        }
    }

    private static Set<String> validateLayers(Set<String> layerFilter) {
        if (layerFilter == null || layerFilter.isEmpty()) {
            return Set.of();
        }
        Set<String> validated = new LinkedHashSet<>();
        for (String raw : layerFilter) {
            if (raw == null || raw.isBlank()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "layerFilter entry must not be blank");
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            if (normalized.length() > 64 || !normalized.matches("[a-z0-9_]+")) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid layerFilter value: " + raw);
            }
            validated.add(normalized);
        }
        return Set.copyOf(validated);
    }

    private static KnowledgeContracts.ScopeMode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "knowledge_scope.mode must not be blank");
        }
        try {
            return KnowledgeContracts.ScopeMode.parse(raw);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, ex.getMessage(), ex);
        }
    }

    private static List<String> stableUniqueIds(List<String> values, int maxCount, String fieldName) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        if (values.size() > maxCount) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, fieldName + " exceeds maximum allowed count of " + maxCount);
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String val : values) {
            seen.add(cleanId(val, fieldName));
        }
        return List.copyOf(seen);
    }

    private static Set<String> normalizeIdSet(@Nullable Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String id : ids) {
            if (id != null && !id.isBlank()) {
                normalized.add(cleanId(id, "corpusId"));
            }
        }
        return Set.copyOf(normalized);
    }

    private static String cleanId(String raw, String fieldName) {
        if (raw == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, fieldName + " must not be null");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_ID_LENGTH) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, fieldName + " length must be between 1 and " + MAX_ID_LENGTH);
        }
        return trimmed;
    }
}
