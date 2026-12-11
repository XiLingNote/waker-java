package com.waker.knowledge.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.lang.Nullable;

/**
 * Layer 3: RAGFlow HTTP knowledge provider supporting scoped vector/document retrieval,
 * dataset catalog listing, document listing, injectable {@link HttpClient}/transport, and error sanitization.
 */
public final class RagFlowProvider
        implements KnowledgeProvider.CatalogKnowledgeProvider, KnowledgeProvider.DocumentCatalogProvider {

    public static final long DEFAULT_TIMEOUT_MILLIS = 10_000L;

    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final List<String> defaultDatasetIds;
    private final Duration timeout;
    private final KnowledgeHttpTransport transport;

    public RagFlowProvider(String baseUrl, String apiKey, List<String> defaultDatasetIds, HttpClient httpClient) {
        this(
                true,
                baseUrl,
                apiKey,
                defaultDatasetIds,
                DEFAULT_TIMEOUT_MILLIS,
                new KnowledgeHttpTransport.JdkHttpKnowledgeTransport(httpClient));
    }

    public RagFlowProvider(
            String baseUrl, String apiKey, List<String> defaultDatasetIds, KnowledgeHttpTransport transport) {
        this(true, baseUrl, apiKey, defaultDatasetIds, DEFAULT_TIMEOUT_MILLIS, transport);
    }

    public RagFlowProvider(
            boolean enabled,
            String baseUrl,
            String apiKey,
            List<String> defaultDatasetIds,
            long timeoutMillis,
            @Nullable HttpClient httpClient) {
        this(
                enabled,
                baseUrl,
                apiKey,
                defaultDatasetIds,
                timeoutMillis,
                httpClient == null
                        ? new KnowledgeHttpTransport.JdkHttpKnowledgeTransport()
                        : new KnowledgeHttpTransport.JdkHttpKnowledgeTransport(httpClient));
    }

    public RagFlowProvider(
            boolean enabled,
            String baseUrl,
            String apiKey,
            List<String> defaultDatasetIds,
            long timeoutMillis,
            KnowledgeHttpTransport transport) {
        this.enabled = enabled;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.defaultDatasetIds = defaultDatasetIds == null ? List.of() : List.copyOf(defaultDatasetIds);
        this.timeout = Duration.ofMillis(timeoutMillis > 0 ? timeoutMillis : DEFAULT_TIMEOUT_MILLIS);
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
    }

    @Override
    public String providerName() {
        return "ragflow";
    }

    @Override
    public KnowledgeContracts.ProviderType providerType() {
        return KnowledgeContracts.ProviderType.RAGFLOW;
    }

    @Override
    public boolean isEnabled() {
        return enabled && !baseUrl.isBlank();
    }

    @Override
    public List<KnowledgeContracts.RetrievalHit> retrieve(KnowledgeContracts.KnowledgeQuery query) {
        ensureConfigured();
        Objects.requireNonNull(query, "query must not be null");
        KnowledgeContracts.KnowledgeScope scope = query.scope();
        if (scope != null && scope.isDisabled()) {
            return List.of();
        }

        List<String> requestedDatasets =
                (scope != null && !scope.allowedCorpusIds().isEmpty()) ? scope.allowedCorpusIds() : defaultDatasetIds;
        List<String> requestedDocuments = scope == null
                ? List.of()
                : scope.documentFiltersByCorpus().values().stream()
                        .flatMap(List::stream)
                        .distinct()
                        .toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", query.query());
        body.put("top_k", query.topK());
        if (!requestedDatasets.isEmpty()) {
            body.put("dataset_ids", requestedDatasets);
        }
        if (!requestedDocuments.isEmpty()) {
            body.put("document_ids", requestedDocuments);
        }

        KnowledgeHttpTransport.HttpResponsePayload response =
                transport.execute(new KnowledgeHttpTransport.HttpRequestPayload(
                        "POST",
                        URI.create(baseUrl + "/api/v1/retrieval"),
                        buildHeaders(true),
                        JsonUtils.toJson(body),
                        timeout));

        JsonNode root = parseAndCheckResponse(response, "RAGFlow retrieval");
        JsonNode chunks = root.path("data").path("chunks");
        if (!chunks.isArray()) {
            return List.of();
        }

        Set<String> allowedCorpora = (scope != null && !scope.allowedCorpusIds().isEmpty())
                ? Set.copyOf(scope.allowedCorpusIds())
                : Set.of();

        List<KnowledgeContracts.RetrievalHit> hits = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            JsonNode chunk = chunks.get(i);
            String content = chunk.path("content").asText("");
            if (content.isBlank()) {
                continue;
            }
            String datasetId = nullableText(chunk, "dataset_id");
            if (!allowedCorpora.isEmpty() && datasetId != null && !allowedCorpora.contains(datasetId)) {
                continue;
            }
            String documentId = nullableText(chunk, "document_id");
            String title = firstNonBlank(
                    chunk.path("document_keyword").asText(null),
                    chunk.path("document_name").asText(null),
                    "Untitled");
            String sourceUri = nullableText(chunk, "url");
            double score = extractScore(chunk);
            String sourceId = firstNonBlank(
                    nullableText(chunk, "id"),
                    "ragflow:" + (datasetId == null ? "default" : datasetId) + ":"
                            + (documentId == null ? String.valueOf(i) : documentId));

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("provider", providerName());
            if (datasetId != null) {
                meta.put("dataset_id", datasetId);
            }
            if (documentId != null) {
                meta.put("document_id", documentId);
            }

            hits.add(new KnowledgeContracts.RetrievalHit(
                    sourceId,
                    KnowledgeContracts.ProviderType.RAGFLOW,
                    providerName(),
                    datasetId,
                    documentId,
                    title,
                    sourceUri,
                    content,
                    score,
                    meta));
        }
        return List.copyOf(hits);
    }

    @Override
    public KnowledgeContracts.RetrievalCatalogPage listCorpora(
            KnowledgeContracts.KnowledgeScope scope, int page, int pageSize, String search) {
        ensureConfigured();
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, 100));
        StringBuilder uri = new StringBuilder(baseUrl)
                .append("/api/v1/datasets?page=")
                .append(safePage)
                .append("&page_size=")
                .append(safeSize);
        if (search != null && !search.isBlank()) {
            uri.append("&name=").append(URLEncoder.encode(search.trim(), StandardCharsets.UTF_8));
        }

        KnowledgeHttpTransport.HttpResponsePayload response =
                transport.execute(new KnowledgeHttpTransport.HttpRequestPayload(
                        "GET", URI.create(uri.toString()), buildHeaders(false), null, timeout));

        JsonNode root = parseAndCheckResponse(response, "RAGFlow catalog");
        List<KnowledgeContracts.RetrievalCatalogItem> items = new ArrayList<>();
        JsonNode data = root.path("data");
        Set<String> allowedCorpora = (scope != null && !scope.allowedCorpusIds().isEmpty())
                ? Set.copyOf(scope.allowedCorpusIds())
                : Set.of();

        if (data.isArray()) {
            for (JsonNode node : data) {
                String id = node.path("id").asText("");
                if (!allowedCorpora.isEmpty() && !allowedCorpora.contains(id)) {
                    continue;
                }
                items.add(new KnowledgeContracts.RetrievalCatalogItem(
                        id,
                        node.path("name").asText(""),
                        node.path("description").asText(""),
                        node.has("document_count")
                                        && !node.path("document_count").isNull()
                                ? node.path("document_count").asInt()
                                : null,
                        nullableText(node, "update_date")));
            }
        }
        long total = root.has("total") ? root.path("total").asLong(items.size()) : items.size();
        boolean hasMore = ((long) safePage * safeSize) < total;
        return new KnowledgeContracts.RetrievalCatalogPage(items, safePage, safeSize, total, hasMore);
    }

    @Override
    public KnowledgeContracts.RetrievalCatalogPage listDocuments(
            String corpusId, KnowledgeContracts.KnowledgeScope scope, int page, int pageSize, String search) {
        ensureConfigured();
        if (corpusId == null || corpusId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "corpusId must not be blank");
        }
        if (scope != null
                && !scope.allowedCorpusIds().isEmpty()
                && !scope.allowedCorpusIds().contains(corpusId.trim())) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Corpus not in authorized allowlist: " + corpusId);
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, 100));
        String encodedCorpus = URLEncoder.encode(corpusId.trim(), StandardCharsets.UTF_8);
        StringBuilder uri = new StringBuilder(baseUrl)
                .append("/api/v1/datasets/")
                .append(encodedCorpus)
                .append("/documents?page=")
                .append(safePage)
                .append("&page_size=")
                .append(safeSize);
        if (search != null && !search.isBlank()) {
            uri.append("&keywords=").append(URLEncoder.encode(search.trim(), StandardCharsets.UTF_8));
        }

        KnowledgeHttpTransport.HttpResponsePayload response =
                transport.execute(new KnowledgeHttpTransport.HttpRequestPayload(
                        "GET", URI.create(uri.toString()), buildHeaders(false), null, timeout));

        JsonNode root = parseAndCheckResponse(response, "RAGFlow documents");
        List<KnowledgeContracts.RetrievalCatalogItem> items = new ArrayList<>();
        JsonNode docs = root.path("data").path("docs");
        if (docs.isArray()) {
            for (JsonNode node : docs) {
                items.add(new KnowledgeContracts.RetrievalCatalogItem(
                        node.path("id").asText(""),
                        node.path("name").asText(""),
                        node.path("type").asText(""),
                        node.has("chunk_count") && !node.path("chunk_count").isNull()
                                ? node.path("chunk_count").asInt()
                                : null,
                        nullableText(node, "update_date")));
            }
        }
        long total =
                root.path("data").has("total") ? root.path("data").path("total").asLong(items.size()) : items.size();
        boolean hasMore = ((long) safePage * safeSize) < total;
        return new KnowledgeContracts.RetrievalCatalogPage(items, safePage, safeSize, total, hasMore);
    }

    private void ensureConfigured() {
        if (!isEnabled()) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "RAGFlow provider is not enabled or configured");
        }
    }

    private Map<String, String> buildHeaders(boolean jsonContent) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        if (jsonContent) {
            headers.put("Content-Type", "application/json");
        }
        if (!apiKey.isBlank()) {
            headers.put("Authorization", "Bearer " + apiKey);
        }
        return headers;
    }

    private JsonNode parseAndCheckResponse(KnowledgeHttpTransport.HttpResponsePayload response, String operation) {
        int status = response.statusCode();
        String body = response.body() == null ? "" : response.body();
        if (status < 200 || status >= 300) {
            throw mapHttpError(status, operation, body);
        }
        if (body.isBlank()) {
            return JsonUtils.mapper().createObjectNode();
        }
        try {
            JsonNode root = JsonUtils.readTree(body);
            if (root.has("code")
                    && root.path("code").isNumber()
                    && root.path("code").asInt() != 0) {
                String sanitizedMsg = sanitizeAndBoundError(root.path("message").asText("upstream error"));
                throw new WakerException(
                        ErrorCode.UPSTREAM_ERROR,
                        operation + " rejected by upstream (code="
                                + root.path("code").asInt() + "): " + sanitizedMsg);
            }
            return root;
        } catch (WakerException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, operation + " returned invalid JSON", ex);
        }
    }

    private WakerException mapHttpError(int status, String operation, String body) {
        String sanitizedDetail = sanitizeAndBoundError(body);
        String suffix = sanitizedDetail.isBlank() ? "" : " - " + sanitizedDetail;
        if (status == 401 || status == 403) {
            return new WakerException(
                    ErrorCode.FORBIDDEN, operation + " access denied (status=" + status + ")" + suffix);
        }
        if (status == 404) {
            return new WakerException(ErrorCode.NOT_FOUND, operation + " resource not found" + suffix);
        }
        if (status == 409) {
            return new WakerException(ErrorCode.CONFLICT, operation + " conflict" + suffix);
        }
        if (status == 429) {
            return new WakerException(ErrorCode.RATE_LIMITED, operation + " rate limited" + suffix);
        }
        if (status == 408 || status == 504) {
            return new WakerException(
                    ErrorCode.UPSTREAM_TIMEOUT, operation + " timed out (status=" + status + ")" + suffix);
        }
        return new WakerException(ErrorCode.UPSTREAM_ERROR, operation + " failed with HTTP status " + status + suffix);
    }

    private String sanitizeAndBoundError(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        List<String> secrets = apiKey.isBlank() ? List.of() : List.of(apiKey);
        String clean = KnowledgeSourceFormatter.sanitizeText(raw, secrets)
                .replaceAll("\\s+", " ")
                .trim();
        return KnowledgeSourceFormatter.truncateSafe(clean, 200, "...");
    }

    private static double extractScore(JsonNode chunk) {
        if (chunk.has("similarity") && chunk.path("similarity").isNumber()) {
            return chunk.path("similarity").asDouble();
        }
        if (chunk.has("score") && chunk.path("score").isNumber()) {
            return chunk.path("score").asDouble();
        }
        if (chunk.has("vector_similarity") && chunk.path("vector_similarity").isNumber()) {
            return chunk.path("vector_similarity").asDouble();
        }
        return 0.0;
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    @Nullable
    private static String nullableText(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.path(field).isNull()) {
            return null;
        }
        String text = node.path(field).asText("");
        return text.isBlank() ? null : text;
    }

    private static String firstNonBlank(@Nullable String... candidates) {
        if (candidates == null) {
            return "";
        }
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }
}
