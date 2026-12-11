package com.waker.runtime.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Strongly typed configuration properties for Waker AgentScope runtime.
 */
@ConfigurationProperties(prefix = "waker.runtime")
public record WakerRuntimeProperties(
        String workspaceRoot,
        String defaultModel,
        int maxConcurrentLlmCalls,
        LlmProperties llm,
        StudioProperties studio,
        StateStoreProperties stateStore) {

    @ConstructorBinding
    public WakerRuntimeProperties {
        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            workspaceRoot = ".waker/workspace";
        }
        if (defaultModel == null || defaultModel.isBlank()) {
            defaultModel = "gemini-3.5-flash-lite";
        }
        if (maxConcurrentLlmCalls < 1) {
            maxConcurrentLlmCalls = 2;
        }
        if (llm == null) {
            llm = LlmProperties.defaults();
        }
        if (studio == null) {
            studio = StudioProperties.defaults();
        }
        if (stateStore == null) {
            stateStore = StateStoreProperties.defaults();
        }
    }

    public WakerRuntimeProperties(String workspaceRoot, String defaultModel, int maxConcurrentLlmCalls) {
        this(
                workspaceRoot,
                defaultModel,
                maxConcurrentLlmCalls,
                LlmProperties.defaults(),
                StudioProperties.defaults(),
                StateStoreProperties.defaults());
    }

    public WakerRuntimeProperties(
            String workspaceRoot,
            String defaultModel,
            int maxConcurrentLlmCalls,
            LlmProperties llm,
            StudioProperties studio) {
        this(workspaceRoot, defaultModel, maxConcurrentLlmCalls, llm, studio, StateStoreProperties.defaults());
    }

    public static WakerRuntimeProperties defaults() {
        return new WakerRuntimeProperties(
                ".waker/workspace",
                "gemini-3.5-flash-lite",
                2,
                LlmProperties.defaults(),
                StudioProperties.defaults(),
                StateStoreProperties.defaults());
    }

    /**
     * LiteLLM / OpenAI-compatible gateway configuration.
     */
    public record LlmProperties(
            String baseUrl,
            String apiKey,
            String endpointPath,
            Boolean stripReasoningEffort,
            long acquireTimeoutMillis,
            Boolean stream,
            int maxIters) {

        public LlmProperties {
            if (baseUrl == null || baseUrl.isBlank()) {
                baseUrl = "http://127.0.0.1:4000/v1";
            }
            if (apiKey == null) {
                apiKey = "";
            }
            if (endpointPath != null && endpointPath.isBlank()) {
                endpointPath = null;
            }
            if (stripReasoningEffort == null) {
                stripReasoningEffort = Boolean.TRUE;
            }
            if (acquireTimeoutMillis < 1L) {
                acquireTimeoutMillis = 60_000L;
            }
            if (stream == null) {
                stream = Boolean.TRUE;
            }
            if (maxIters < 1) {
                maxIters = 12;
            }
        }

        public boolean isStripReasoningEffort() {
            return Boolean.TRUE.equals(stripReasoningEffort);
        }

        public boolean isStream() {
            return Boolean.TRUE.equals(stream);
        }

        public static LlmProperties defaults() {
            return new LlmProperties("http://127.0.0.1:4000/v1", "", null, true, 60_000L, true, 12);
        }
    }

    /**
     * Optional AgentScope Studio tracing and message forwarding configuration.
     */
    public record StudioProperties(
            boolean enabled,
            String studioUrl,
            String tracingUrl,
            String project,
            String runName,
            int maxRetries,
            int reconnectAttempts) {

        public StudioProperties {
            if (studioUrl == null || studioUrl.isBlank()) {
                studioUrl = "http://127.0.0.1:3000";
            }
            if (tracingUrl != null && tracingUrl.isBlank()) {
                tracingUrl = null;
            }
            if (project == null || project.isBlank()) {
                project = "waker-java";
            }
            if (runName == null || runName.isBlank()) {
                runName = "waker-runtime";
            }
            if (maxRetries < 0) {
                maxRetries = 2;
            }
            if (reconnectAttempts < 0) {
                reconnectAttempts = 1;
            }
        }

        public static StudioProperties defaults() {
            return new StudioProperties(false, "http://127.0.0.1:3000", null, "waker-java", "waker-runtime", 2, 1);
        }
    }

    /**
     * AgentScope {@code AgentStateStore} persistence backend configuration ({@code memory} | {@code redis} | {@code file}).
     */
    public record StateStoreProperties(String type, String keyPrefix, long ttlSeconds, String fileRoot) {

        public StateStoreProperties {
            if (type == null || type.isBlank()) {
                type = "memory";
            } else {
                type = type.trim();
            }
            if (keyPrefix == null || keyPrefix.isBlank()) {
                keyPrefix = "waker:agent:state";
            } else {
                keyPrefix = keyPrefix.trim();
            }
            if (ttlSeconds < 0L) {
                ttlSeconds = 0L;
            }
            if (fileRoot == null || fileRoot.isBlank()) {
                fileRoot = ".waker/state";
            } else {
                fileRoot = fileRoot.trim();
            }
        }

        public static StateStoreProperties defaults() {
            return new StateStoreProperties("memory", "waker:agent:state", 604_800L, ".waker/state");
        }
    }
}
