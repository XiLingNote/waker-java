package com.waker.knowledge.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Strongly typed configuration properties for Waker 5-layer enterprise knowledge base and DeerMem memory.
 */
@ConfigurationProperties(prefix = "waker.knowledge")
public record WakerKnowledgeProperties(
        Boolean enabled,
        long aggregateTimeoutMillis,
        boolean failFastOnProviderError,
        RagFlowProperties ragflow,
        LightRagProperties lightrag,
        ScopeProperties scope,
        SourceProperties source,
        MemoryProperties memory) {

    @ConstructorBinding
    public WakerKnowledgeProperties {
        if (enabled == null) {
            enabled = Boolean.TRUE;
        }
        if (aggregateTimeoutMillis <= 0L) {
            aggregateTimeoutMillis = 15_000L;
        }
        if (ragflow == null) {
            ragflow = RagFlowProperties.defaults();
        }
        if (lightrag == null) {
            lightrag = LightRagProperties.defaults();
        }
        if (scope == null) {
            scope = ScopeProperties.defaults();
        }
        if (source == null) {
            source = SourceProperties.defaults();
        }
        if (memory == null) {
            memory = MemoryProperties.defaults();
        }
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    public static WakerKnowledgeProperties defaults() {
        return new WakerKnowledgeProperties(
                Boolean.TRUE,
                15_000L,
                false,
                RagFlowProperties.defaults(),
                LightRagProperties.defaults(),
                ScopeProperties.defaults(),
                SourceProperties.defaults(),
                MemoryProperties.defaults());
    }

    public record RagFlowProperties(
            boolean enabled, String baseUrl, String apiKey, List<String> defaultDatasetIds, long timeoutMillis) {

        public RagFlowProperties {
            baseUrl = baseUrl == null ? "" : baseUrl.trim();
            apiKey = apiKey == null ? "" : apiKey;
            defaultDatasetIds = defaultDatasetIds == null ? List.of() : List.copyOf(defaultDatasetIds);
            if (timeoutMillis <= 0L) {
                timeoutMillis = 10_000L;
            }
        }

        public static RagFlowProperties defaults() {
            return new RagFlowProperties(false, "", "", List.of(), 10_000L);
        }
    }

    public record LightRagProperties(
            boolean enabled,
            String baseUrl,
            String apiKey,
            String defaultMode,
            Boolean onlyNeedContext,
            long timeoutMillis) {

        public LightRagProperties {
            baseUrl = baseUrl == null ? "" : baseUrl.trim();
            apiKey = apiKey == null ? "" : apiKey;
            if (defaultMode == null || defaultMode.isBlank()) {
                defaultMode = "hybrid";
            } else {
                defaultMode = defaultMode.trim();
            }
            if (onlyNeedContext == null) {
                onlyNeedContext = Boolean.TRUE;
            }
            if (timeoutMillis <= 0L) {
                timeoutMillis = 10_000L;
            }
        }

        public boolean isOnlyNeedContext() {
            return Boolean.TRUE.equals(onlyNeedContext);
        }

        public static LightRagProperties defaults() {
            return new LightRagProperties(false, "", "", "hybrid", Boolean.TRUE, 10_000L);
        }
    }

    public record ScopeProperties(
            int maxQueryLength,
            int defaultTopK,
            int maxTopK,
            List<String> allowedCorpusIds,
            boolean strictCorpusAllowlist) {

        public ScopeProperties {
            if (maxQueryLength <= 0) {
                maxQueryLength = 4096;
            }
            if (defaultTopK <= 0) {
                defaultTopK = 5;
            }
            if (maxTopK <= 0) {
                maxTopK = 50;
            }
            allowedCorpusIds = allowedCorpusIds == null ? List.of() : List.copyOf(allowedCorpusIds);
        }

        public static ScopeProperties defaults() {
            return new ScopeProperties(4096, 5, 50, List.of(), false);
        }
    }

    public record SourceProperties(int maxCharsPerHit, int maxTotalChars, int maxSnippetChars) {

        public SourceProperties {
            if (maxCharsPerHit <= 0) {
                maxCharsPerHit = 800;
            }
            if (maxTotalChars <= 0) {
                maxTotalChars = 8000;
            }
            if (maxSnippetChars <= 0) {
                maxSnippetChars = 240;
            }
        }

        public static SourceProperties defaults() {
            return new SourceProperties(800, 8000, 240);
        }
    }

    public record MemoryProperties(
            int maxFactsPerScope,
            double defaultHalfLifeDays,
            int promotionMinAccessCount,
            double promotionMinConfidence,
            double correctionBoostDelta,
            int maxMessageChars) {

        public MemoryProperties {
            if (maxFactsPerScope <= 0) {
                maxFactsPerScope = 50;
            }
            if (defaultHalfLifeDays <= 0.0) {
                defaultHalfLifeDays = 30.0;
            }
            if (promotionMinAccessCount <= 0) {
                promotionMinAccessCount = 2;
            }
            if (promotionMinConfidence <= 0.0 || promotionMinConfidence > 1.0) {
                promotionMinConfidence = 0.80;
            }
            if (correctionBoostDelta <= 0.0) {
                correctionBoostDelta = 0.35;
            }
            if (maxMessageChars <= 0) {
                maxMessageChars = 4000;
            }
        }

        public static MemoryProperties defaults() {
            return new MemoryProperties(50, 30.0, 2, 0.80, 0.35, 4000);
        }
    }
}
