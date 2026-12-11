package com.waker.knowledge.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.lang.Nullable;

/**
 * Layer 3: LightRAG HTTP knowledge provider supporting hybrid/local/global/naive/mix graph+vector modes,
 * injectable {@link HttpClient}/transport, timeouts, and error sanitization.
 */
public final class LightRagProvider
        implements KnowledgeProvider.GraphEntriesKnowledgeProvider, KnowledgeProvider.EntityRelationsKnowledgeProvider {

    public static final long DEFAULT_TIMEOUT_MILLIS = 10_000L;
    private static final Set<String> SUPPORTED_MODES = Set.of("hybrid", "local", "global", "naive", "mix");
    private static final List<String> GRAPH_PARAM_KEYS = List.of(
            "hl_keywords",
            "ll_keywords",
            "max_token_for_text_unit",
            "max_token_for_global_context",
            "max_token_for_local_context",
            "response_type",
            "history_turns");

    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final String defaultMode;
    private final boolean onlyNeedContext;
    private final Duration timeout;
    private final KnowledgeHttpTransport transport;

    public LightRagProvider(String baseUrl, String apiKey, HttpClient httpClient) {
        this(
                true,
                baseUrl,
                apiKey,
                "hybrid",
                true,
                DEFAULT_TIMEOUT_MILLIS,
                new KnowledgeHttpTransport.JdkHttpKnowledgeTransport(httpClient));
    }

    public LightRagProvider(String baseUrl, String apiKey, KnowledgeHttpTransport transport) {
        this(true, baseUrl, apiKey, "hybrid", true, DEFAULT_TIMEOUT_MILLIS, transport);
    }

    public LightRagProvider(
            boolean enabled,
            String baseUrl,
            String apiKey,
            String defaultMode,
            boolean onlyNeedContext,
            long timeoutMillis,
            @Nullable HttpClient httpClient) {
        this(
                enabled,
                baseUrl,
                apiKey,
                defaultMode,
                onlyNeedContext,
                timeoutMillis,
                httpClient == null
                        ? new KnowledgeHttpTransport.JdkHttpKnowledgeTransport()
                        : new KnowledgeHttpTransport.JdkHttpKnowledgeTransport(httpClient));
    }

    public LightRagProvider(
            boolean enabled,
            String baseUrl,
            String apiKey,
            String defaultMode,
            boolean onlyNeedContext,
            long timeoutMillis,
            KnowledgeHttpTransport transport) {
        this.enabled = enabled;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.defaultMode = normalizeMode(defaultMode);
        this.onlyNeedContext = onlyNeedContext;
        this.timeout = Duration.ofMillis(timeoutMillis > 0 ? timeoutMillis : DEFAULT_TIMEOUT_MILLIS);
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
    }

    @Override
    public String providerName() {
        return "lightrag";
    }

    @Override
    public KnowledgeContracts.ProviderType providerType() {
        return KnowledgeContracts.ProviderType.LIGHTRAG;
    }

    @Override
    public boolean isEnabled() {
        return enabled && !baseUrl.isBlank();
    }

    @Override
    public List<KnowledgeContracts.RetrievalHit> retrieve(KnowledgeContracts.KnowledgeQuery query) {
        Objects.requireNonNull(query, "query must not be null");
        String requestedMode = resolveMode(query);
        return executeQuery(query, requestedMode);
    }

    @Override
    public List<KnowledgeContracts.RetrievalHit> searchEntries(KnowledgeContracts.KnowledgeQuery query) {
        Objects.requireNonNull(query, "query must not be null");
        return executeQuery(query, "local");
    }

    @Override
    public List<KnowledgeContracts.RetrievalHit> searchRelations(KnowledgeContracts.KnowledgeQuery query) {
        Objects.requireNonNull(query, "query must not be null");
        return executeQuery(query, "global");
    }

    private List<KnowledgeContracts.RetrievalHit> executeQuery(KnowledgeContracts.KnowledgeQuery query, String mode) {
        ensureConfigured();
        KnowledgeContracts.KnowledgeScope scope = query.scope();
        if (scope != null && scope.isDisabled()) {
            return List.of();
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query.query());
        body.put("mode", mode);
        body.put("top_k", query.topK());
        body.put("only_need_context", onlyNeedContext);

        if (scope != null && !scope.allowedCorpusIds().isEmpty()) {
            body.put("dataset_ids", scope.allowedCorpusIds());
        }
        if (scope != null && scope.workspaceId() != null) {
            body.put("workspace_id", scope.workspaceId());
        }
        for (String paramKey : GRAPH_PARAM_KEYS) {
            if (query.metadata().containsKey(paramKey)) {
                body.put(paramKey, query.metadata().get(paramKey));
            }
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Content-Type", "application/json");
        if (!apiKey.isBlank()) {
            headers.put("X-API-Key", apiKey);
        }
        if (scope != null && scope.workspaceId() != null) {
            headers.put("LIGHTRAG-WORKSPACE", scope.workspaceId());
        }

        KnowledgeHttpTransport.HttpResponsePayload response =
                transport.execute(new KnowledgeHttpTransport.HttpRequestPayload(
                        "POST", URI.create(baseUrl + "/query"), headers, JsonUtils.toJson(body), timeout));

        JsonNode root = parseResponse(response);
        return parseHits(root, mode, query.topK(), scope);
    }

    private JsonNode parseResponse(KnowledgeHttpTransport.HttpResponsePayload response) {
        int status = response.statusCode();
        String body = response.body() == null ? "" : response.body();
        if (status < 200 || status >= 300) {
            throw mapHttpError(status, body);
        }
        if (body.isBlank()) {
            return JsonUtils.mapper().createObjectNode();
        }
        try {
            return JsonUtils.readTree(body);
        } catch (Exception ex) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "LightRAG returned invalid JSON", ex);
        }
    }

    private List<KnowledgeContracts.RetrievalHit> parseHits(
            JsonNode root, String mode, int topK, @Nullable KnowledgeContracts.KnowledgeScope scope) {
        List<KnowledgeContracts.RetrievalHit> hits = new ArrayList<>();
        Set<String> allowedCorpora = (scope != null && !scope.allowedCorpusIds().isEmpty())
                ? Set.copyOf(scope.allowedCorpusIds())
                : Set.of();

        JsonNode chunksNode = firstArray(root, "chunks", "contexts", "references");
        if (chunksNode == null && root.has("data")) {
            chunksNode = firstArray(root.path("data"), "chunks", "contexts", "references");
        }
        if (chunksNode != null && chunksNode.isArray()) {
            for (int i = 0; i < chunksNode.size() && hits.size() < topK; i++) {
                JsonNode item = chunksNode.get(i);
                String content = firstNonBlank(
                        item.path("content").asText(null),
                        item.path("text").asText(null),
                        item.path("snippet").asText(null));
                if (content.isBlank()) {
                    continue;
                }
                String corpusId = nullableText(item, "corpus_id");
                if (corpusId == null) {
                    corpusId = nullableText(item, "dataset_id");
                }
                if (!allowedCorpora.isEmpty() && corpusId != null && !allowedCorpora.contains(corpusId)) {
                    continue;
                }
                String docId = firstNonBlank(
                        nullableText(item, "document_id"), nullableText(item, "reference_id"), mode + "-" + i);
                String title = firstNonBlank(
                        nullableText(item, "title"), nullableText(item, "file_path"), "LightRAG (" + mode + ")");
                String uri = nullableText(item, "file_path");
                double score = extractScore(item, Math.max(0.1, 1.0 - (i * 0.05)));

                hits.add(new KnowledgeContracts.RetrievalHit(
                        "lightrag:" + mode + ":" + docId,
                        KnowledgeContracts.ProviderType.LIGHTRAG,
                        providerName(),
                        corpusId,
                        docId,
                        title,
                        uri,
                        content,
                        score,
                        Map.of("mode", mode, "provider", providerName())));
            }
        }

        if (hits.isEmpty() && root.has("response")) {
            String responseText = root.path("response").asText("").trim();
            if (!responseText.isBlank()) {
                hits.add(new KnowledgeContracts.RetrievalHit(
                        "lightrag:" + mode + ":response",
                        KnowledgeContracts.ProviderType.LIGHTRAG,
                        providerName(),
                        null,
                        mode,
                        "LightRAG (" + mode + ")",
                        null,
                        responseText,
                        0.9,
                        Map.of("mode", mode, "provider", providerName())));
            }
        }
        return List.copyOf(hits);
    }

    private void ensureConfigured() {
        if (!isEnabled()) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "LightRAG provider is not enabled or configured");
        }
    }

    private String resolveMode(KnowledgeContracts.KnowledgeQuery query) {
        String candidate = query.lightRagMode();
        if (candidate == null || candidate.isBlank()) {
            return defaultMode;
        }
        String normalized = candidate.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_MODES.contains(normalized)) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unsupported LightRAG mode: " + candidate);
        }
        return normalized;
    }

    private WakerException mapHttpError(int status, String body) {
        String sanitizedDetail = sanitizeAndBoundError(body);
        String suffix = sanitizedDetail.isBlank() ? "" : " - " + sanitizedDetail;
        if (status == 401 || status == 403) {
            return new WakerException(ErrorCode.FORBIDDEN, "LightRAG access denied (status=" + status + ")" + suffix);
        }
        if (status == 404) {
            return new WakerException(ErrorCode.NOT_FOUND, "LightRAG resource not found" + suffix);
        }
        if (status == 409) {
            return new WakerException(ErrorCode.CONFLICT, "LightRAG conflict" + suffix);
        }
        if (status == 429) {
            return new WakerException(ErrorCode.RATE_LIMITED, "LightRAG rate limited" + suffix);
        }
        if (status == 408 || status == 504) {
            return new WakerException(
                    ErrorCode.UPSTREAM_TIMEOUT, "LightRAG timed out (status=" + status + ")" + suffix);
        }
        return new WakerException(ErrorCode.UPSTREAM_ERROR, "LightRAG failed with HTTP status " + status + suffix);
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

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "hybrid";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return SUPPORTED_MODES.contains(normalized) ? normalized : "hybrid";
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
    private static JsonNode firstArray(JsonNode root, String... fields) {
        if (root == null) {
            return null;
        }
        for (String field : fields) {
            if (root.has(field) && root.path(field).isArray()) {
                return root.path(field);
            }
        }
        return null;
    }

    private static double extractScore(JsonNode node, double fallback) {
        if (node.has("score") && node.path("score").isNumber()) {
            return node.path("score").asDouble();
        }
        if (node.has("similarity") && node.path("similarity").isNumber()) {
            return node.path("similarity").asDouble();
        }
        return fallback;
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
