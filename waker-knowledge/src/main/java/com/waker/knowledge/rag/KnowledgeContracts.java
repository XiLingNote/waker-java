package com.waker.knowledge.rag;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Layer 1/2/3/4 contracts for Waker's 5-layer enterprise knowledge architecture.
 */
public final class KnowledgeContracts {

    private KnowledgeContracts() {}

    /**
     * Knowledge retrieval provider types across the enterprise knowledge layers.
     */
    public enum ProviderType {
        PROJECT_DOCUMENT("project_document"),
        RAGFLOW("ragflow"),
        LIGHTRAG("lightrag"),
        PROJECT_MEMORY("project_memory"),
        CUSTOM("custom");

        private final String layerKey;

        ProviderType(String layerKey) {
            this.layerKey = layerKey;
        }

        public String layerKey() {
            return layerKey;
        }

        public static ProviderType fromLayerKey(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            for (ProviderType type : values()) {
                if (type.layerKey.equals(normalized)
                        || type.name().toLowerCase(Locale.ROOT).equals(normalized)) {
                    return type;
                }
            }
            return null;
        }
    }

    /**
     * Scope enforcement mode for knowledge retrieval.
     */
    public enum ScopeMode {
        ALL,
        SELECTED,
        DISABLED;

        public static ScopeMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return ALL;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "all" -> ALL;
                case "selected" -> SELECTED;
                case "disabled" -> DISABLED;
                default -> throw new IllegalArgumentException("Unsupported scope mode: " + raw);
            };
        }
    }

    /**
     * Retrieval capability flags exposed by a {@link KnowledgeProvider}.
     */
    public record KnowledgeCapabilities(Set<String> operations) {
        public KnowledgeCapabilities {
            operations = operations == null ? Set.of() : Set.copyOf(operations);
        }

        public boolean supports(String operation) {
            return operation != null && operations.contains(operation);
        }
    }

    /**
     * Validated retrieval scope enforcing tenant/user, project, workspace, corpus allowlist, and layer filtering.
     */
    public record KnowledgeScope(
            String userId,
            String authenticatedUserId,
            String projectId,
            String workspaceId,
            List<String> allowedCorpusIds,
            Map<String, List<String>> documentFiltersByCorpus,
            Set<String> layerFilter,
            ScopeMode mode) {

        public KnowledgeScope {
            userId = normalizeNullable(userId);
            authenticatedUserId = normalizeNullable(authenticatedUserId);
            projectId = normalizeNullable(projectId);
            workspaceId = normalizeNullable(workspaceId);
            allowedCorpusIds = immutableUniqueList(allowedCorpusIds);
            documentFiltersByCorpus = copyFilterMap(documentFiltersByCorpus);
            layerFilter = normalizeLayers(layerFilter);
            mode = mode == null ? ScopeMode.ALL : mode;
        }

        public static KnowledgeScope ofUser(String userId) {
            return new KnowledgeScope(userId, userId, null, null, List.of(), Map.of(), Set.of(), ScopeMode.ALL);
        }

        public static KnowledgeScope ofProject(String userId, String projectId) {
            return new KnowledgeScope(userId, userId, projectId, null, List.of(), Map.of(), Set.of(), ScopeMode.ALL);
        }

        public static KnowledgeScope of(
                String userId,
                String projectId,
                String workspaceId,
                List<String> allowedCorpusIds,
                Set<String> layerFilter) {
            ScopeMode resolvedMode =
                    (allowedCorpusIds != null && !allowedCorpusIds.isEmpty()) ? ScopeMode.SELECTED : ScopeMode.ALL;
            return new KnowledgeScope(
                    userId, userId, projectId, workspaceId, allowedCorpusIds, Map.of(), layerFilter, resolvedMode);
        }

        public boolean isDisabled() {
            return mode == ScopeMode.DISABLED;
        }

        public boolean allowsLayer(ProviderType providerType, String providerName) {
            if (layerFilter.isEmpty()) {
                return true;
            }
            if (providerType != null && layerFilter.contains(providerType.layerKey())) {
                return true;
            }
            if (providerName != null && !providerName.isBlank()) {
                return layerFilter.contains(providerName.trim().toLowerCase(Locale.ROOT));
            }
            return false;
        }
    }

    /**
     * Structured query payload passed across L1 -> L2/L3 -> L4.
     */
    public record KnowledgeQuery(
            String query, int topK, KnowledgeScope scope, String lightRagMode, Map<String, Object> metadata) {

        public KnowledgeQuery {
            query = query == null ? "" : query.trim();
            lightRagMode = (lightRagMode == null || lightRagMode.isBlank())
                    ? "hybrid"
                    : lightRagMode.trim().toLowerCase(Locale.ROOT);
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        public static KnowledgeQuery of(String query, int topK, KnowledgeScope scope) {
            return new KnowledgeQuery(query, topK, scope, "hybrid", Map.of());
        }
    }

    /**
     * Raw retrieval hit returned by an L2/L3 provider before L4 formatting/redaction.
     */
    public record RetrievalHit(
            String sourceId,
            ProviderType providerType,
            String providerName,
            @JsonProperty("corpus_id") String corpusId,
            @JsonProperty("document_id") String documentId,
            String title,
            @JsonProperty("source_uri") String sourceUri,
            String content,
            double score,
            Map<String, Object> metadata) {

        public RetrievalHit {
            providerType = providerType == null ? ProviderType.CUSTOM : providerType;
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    /**
     * Sanitized citation source separated for UI reference cards.
     */
    public record KnowledgeSource(
            String citation,
            ProviderType providerType,
            String providerName,
            @JsonProperty("corpus_id") String corpusId,
            @JsonProperty("document_id") String documentId,
            String title,
            @JsonProperty("source_uri") String sourceUri,
            double score,
            String snippet) {}

    /**
     * Consolidated retrieval response containing formatted LLM context, sanitized sources, and partial-degradation errors.
     */
    public record RetrievalResult(
            List<RetrievalHit> hits,
            List<KnowledgeSource> sources,
            String formattedContext,
            boolean truncated,
            Map<String, String> providerErrors) {

        public RetrievalResult {
            hits = hits == null ? List.of() : List.copyOf(hits);
            sources = sources == null ? List.of() : List.copyOf(sources);
            formattedContext = formattedContext == null ? "" : formattedContext;
            providerErrors = providerErrors == null ? Map.of() : Map.copyOf(providerErrors);
        }
    }

    /**
     * Dataset or document catalog item for knowledge browsing APIs.
     */
    public record RetrievalCatalogItem(
            String id,
            String name,
            String description,
            @JsonProperty("document_count") Integer documentCount,
            @JsonProperty("updated_at") String updatedAt) {}

    /**
     * Paginated dataset/document catalog response.
     */
    public record RetrievalCatalogPage(
            List<RetrievalCatalogItem> items,
            int page,
            @JsonProperty("page_size") int pageSize,
            long total,
            @JsonProperty("has_more") boolean hasMore) {

        public RetrievalCatalogPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    private static String normalizeNullable(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static List<String> immutableUniqueList(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String entry : raw) {
            if (entry != null && !entry.isBlank()) {
                seen.add(entry.trim());
            }
        }
        return List.copyOf(seen);
    }

    private static Map<String, List<String>> copyFilterMap(Map<String, List<String>> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : raw.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank()) {
                copy.put(entry.getKey().trim(), immutableUniqueList(entry.getValue()));
            }
        }
        return Map.copyOf(copy);
    }

    private static Set<String> normalizeLayers(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String layer : raw) {
            if (layer != null && !layer.isBlank()) {
                normalized.add(layer.trim().toLowerCase(Locale.ROOT).replace('-', '_'));
            }
        }
        return Set.copyOf(normalized);
    }
}
