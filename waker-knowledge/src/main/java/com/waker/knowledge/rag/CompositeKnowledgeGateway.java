package com.waker.knowledge.rag;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.trace.TraceContext;
import com.waker.knowledge.KnowledgeGateway;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.lang.Nullable;

/**
 * 5-layer enterprise knowledge gateway implementing {@link KnowledgeGateway}.
 *
 * <p>Orchestrates:
 * L1 {@link KnowledgeScopeValidator} ->
 * L2/L3 concurrent multi-source {@link KnowledgeProvider} retrieval (ProjectDocs / RAGFlow / LightRAG) ->
 * deduplication & reranking ->
 * L4 {@link KnowledgeSourceFormatter} redaction & truncation.
 */
public final class CompositeKnowledgeGateway implements KnowledgeGateway, AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(CompositeKnowledgeGateway.class);
    public static final long DEFAULT_AGGREGATE_TIMEOUT_MILLIS = 15_000L;

    private final KnowledgeScopeValidator scopeValidator;
    private final List<KnowledgeProvider> providers;
    private final KnowledgeSourceFormatter sourceFormatter;
    private final long aggregateTimeoutMillis;
    private final boolean failFastOnProviderError;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public CompositeKnowledgeGateway(
            KnowledgeScopeValidator scopeValidator,
            List<KnowledgeProvider> providers,
            KnowledgeSourceFormatter sourceFormatter) {
        this(scopeValidator, providers, sourceFormatter, DEFAULT_AGGREGATE_TIMEOUT_MILLIS, false);
    }

    public CompositeKnowledgeGateway(
            KnowledgeScopeValidator scopeValidator,
            List<KnowledgeProvider> providers,
            KnowledgeSourceFormatter sourceFormatter,
            long aggregateTimeoutMillis,
            boolean failFastOnProviderError) {
        this.scopeValidator = Objects.requireNonNull(scopeValidator, "scopeValidator must not be null");
        this.providers = providers == null ? List.of() : List.copyOf(providers);
        this.sourceFormatter = Objects.requireNonNull(sourceFormatter, "sourceFormatter must not be null");
        this.aggregateTimeoutMillis =
                aggregateTimeoutMillis > 0 ? aggregateTimeoutMillis : DEFAULT_AGGREGATE_TIMEOUT_MILLIS;
        this.failFastOnProviderError = failFastOnProviderError;
    }

    @Override
    public List<SearchHit> search(String projectId, String userId, String query, int topK) {
        KnowledgeContracts.KnowledgeScope scope = KnowledgeContracts.KnowledgeScope.ofProject(userId, projectId);
        KnowledgeContracts.KnowledgeQuery request = KnowledgeContracts.KnowledgeQuery.of(query, topK, scope);
        KnowledgeContracts.RetrievalResult result = retrieve(request);

        List<SearchHit> hits = new ArrayList<>(result.hits().size());
        for (int i = 0; i < result.hits().size(); i++) {
            KnowledgeContracts.RetrievalHit hit = result.hits().get(i);
            String excerpt = i < result.sources().size()
                    ? result.sources().get(i).snippet()
                    : KnowledgeSourceFormatter.truncateSafe(
                            hit.content(), KnowledgeSourceFormatter.DEFAULT_MAX_SNIPPET_CHARS, "...");
            String sourceId = (hit.sourceId() != null && !hit.sourceId().isBlank())
                    ? hit.sourceId()
                    : (hit.documentId() != null ? hit.documentId() : hit.providerName() + "-" + i);
            hits.add(new SearchHit(sourceId, hit.title(), excerpt, hit.score()));
        }
        return List.copyOf(hits);
    }

    public KnowledgeContracts.RetrievalResult retrieve(KnowledgeContracts.KnowledgeQuery query) {
        return retrieve(query, null);
    }

    public KnowledgeContracts.RetrievalResult retrieve(
            KnowledgeContracts.KnowledgeQuery query, @Nullable Collection<String> callerCorpusAllowlist) {
        KnowledgeContracts.KnowledgeQuery validatedQuery = scopeValidator.validate(query, callerCorpusAllowlist);
        KnowledgeContracts.KnowledgeScope scope = validatedQuery.scope();
        if (scope.isDisabled()) {
            return new KnowledgeContracts.RetrievalResult(
                    List.of(), List.of(), "Knowledge retrieval is disabled for this request.", false, Map.of());
        }

        List<KnowledgeProvider> activeProviders = providers.stream()
                .filter(Objects::nonNull)
                .filter(KnowledgeProvider::isEnabled)
                .filter(p -> scope.allowsLayer(p.providerType(), p.providerName()))
                .toList();

        if (activeProviders.isEmpty()) {
            return new KnowledgeContracts.RetrievalResult(
                    List.of(), List.of(), "No relevant knowledge found.", false, Map.of());
        }

        List<KnowledgeContracts.RetrievalHit> rawHits = new ArrayList<>();
        Map<String, String> providerErrors = new LinkedHashMap<>();

        if (activeProviders.size() == 1) {
            executeSingleProvider(activeProviders.get(0), validatedQuery, rawHits, providerErrors);
        } else {
            executeConcurrently(activeProviders, validatedQuery, rawHits, providerErrors);
        }

        List<KnowledgeContracts.RetrievalHit> authorizedHits = scopeValidator.filterAuthorizedHits(rawHits, scope);
        List<KnowledgeContracts.RetrievalHit> mergedAndRanked =
                deduplicateAndRank(authorizedHits, validatedQuery.topK());

        KnowledgeSourceFormatter.FormattedKnowledge formatted = sourceFormatter.format(mergedAndRanked);
        return new KnowledgeContracts.RetrievalResult(
                formatted.sanitizedHits(),
                formatted.sourceArtifact(),
                formatted.llmText(),
                formatted.truncated(),
                providerErrors);
    }

    public List<KnowledgeProvider> registeredProviders() {
        return providers;
    }

    private void executeSingleProvider(
            KnowledgeProvider provider,
            KnowledgeContracts.KnowledgeQuery query,
            List<KnowledgeContracts.RetrievalHit> targetHits,
            Map<String, String> providerErrors) {
        try {
            List<KnowledgeContracts.RetrievalHit> hits = provider.retrieve(query);
            if (hits != null) {
                targetHits.addAll(hits);
            }
        } catch (Throwable ex) {
            handleProviderFailure(provider, ex, providerErrors);
        }
    }

    private void executeConcurrently(
            List<KnowledgeProvider> activeProviders,
            KnowledgeContracts.KnowledgeQuery query,
            List<KnowledgeContracts.RetrievalHit> targetHits,
            Map<String, String> providerErrors) {
        TraceContext parentTrace = TraceContext.current();
        List<ProviderTask> tasks = new ArrayList<>(activeProviders.size());
        for (KnowledgeProvider provider : activeProviders) {
            CompletableFuture<List<KnowledgeContracts.RetrievalHit>> future = CompletableFuture.supplyAsync(
                    () -> {
                        try (TraceContext.Scope ignored = parentTrace.openScope()) {
                            List<KnowledgeContracts.RetrievalHit> hits = provider.retrieve(query);
                            return hits == null ? List.of() : hits;
                        }
                    },
                    virtualExecutor);
            tasks.add(new ProviderTask(provider, future));
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(aggregateTimeoutMillis);
        for (ProviderTask task : tasks) {
            long remainingMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
                List<KnowledgeContracts.RetrievalHit> hits = task.future().get(remainingMillis, TimeUnit.MILLISECONDS);
                targetHits.addAll(hits);
            } catch (TimeoutException ex) {
                task.future().cancel(true);
                handleProviderFailure(
                        task.provider(),
                        new WakerException(
                                ErrorCode.UPSTREAM_TIMEOUT,
                                "Knowledge provider timed out: "
                                        + task.provider().providerName(),
                                ex),
                        providerErrors);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                task.future().cancel(true);
                throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Knowledge retrieval interrupted", ex);
            } catch (Exception ex) {
                Throwable cause = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
                if (ex.getCause() != null) {
                    cause = ex.getCause();
                }
                handleProviderFailure(task.provider(), cause, providerErrors);
            }
        }
    }

    private void handleProviderFailure(
            KnowledgeProvider provider, Throwable error, Map<String, String> providerErrors) {
        if (error instanceof WakerException wex && isNonRecoverableSecurityOrValidationError(wex.errorCode())) {
            throw wex;
        }
        if (failFastOnProviderError) {
            if (error instanceof WakerException wex) {
                throw wex;
            }
            throw new WakerException(
                    ErrorCode.UPSTREAM_ERROR, "Knowledge provider failed: " + provider.providerName(), error);
        }
        String sanitizedMsg = KnowledgeSourceFormatter.truncateSafe(
                KnowledgeSourceFormatter.sanitizeText(
                        error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(), List.of()),
                200,
                "...");
        log.warn("Knowledge provider '{}' degraded gracefully: {}", provider.providerName(), sanitizedMsg);
        providerErrors.put(provider.providerName(), sanitizedMsg);
    }

    private static boolean isNonRecoverableSecurityOrValidationError(ErrorCode errorCode) {
        return errorCode == ErrorCode.FORBIDDEN
                || errorCode == ErrorCode.UNAUTHORIZED
                || errorCode == ErrorCode.INVALID_ARGUMENT;
    }

    private static List<KnowledgeContracts.RetrievalHit> deduplicateAndRank(
            List<KnowledgeContracts.RetrievalHit> hits, int topK) {
        if (hits.isEmpty()) {
            return List.of();
        }
        Map<String, KnowledgeContracts.RetrievalHit> deduped = new LinkedHashMap<>();
        for (KnowledgeContracts.RetrievalHit hit : hits) {
            String key = dedupKey(hit);
            KnowledgeContracts.RetrievalHit existing = deduped.get(key);
            if (existing == null || compareHits(hit, existing) < 0) {
                deduped.put(key, hit);
            }
        }
        return deduped.values().stream()
                .sorted(CompositeKnowledgeGateway::compareHits)
                .limit(Math.max(1, topK))
                .toList();
    }

    private static int compareHits(KnowledgeContracts.RetrievalHit a, KnowledgeContracts.RetrievalHit b) {
        int byScore = Double.compare(b.score(), a.score());
        if (byScore != 0) {
            return byScore;
        }
        return Integer.compare(providerPriority(a.providerType()), providerPriority(b.providerType()));
    }

    private static int providerPriority(KnowledgeContracts.ProviderType type) {
        if (type == null) {
            return 99;
        }
        return switch (type) {
            case PROJECT_DOCUMENT -> 1;
            case RAGFLOW -> 2;
            case LIGHTRAG -> 3;
            case PROJECT_MEMORY -> 4;
            case CUSTOM -> 5;
        };
    }

    private static String dedupKey(KnowledgeContracts.RetrievalHit hit) {
        String normalizedContent = hit.content() == null
                ? ""
                : hit.content().trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        String contentHash = sha256Hex(normalizedContent);
        if (hit.documentId() != null && !hit.documentId().isBlank()) {
            return (hit.corpusId() == null ? "" : hit.corpusId()) + "::" + hit.documentId() + "::" + contentHash;
        }
        return contentHash;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        virtualExecutor.shutdownNow();
    }

    private record ProviderTask(
            KnowledgeProvider provider, CompletableFuture<List<KnowledgeContracts.RetrievalHit>> future) {}
}
