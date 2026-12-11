package com.waker.runtime.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for Waker AgentScope runtime.
 */
@ConfigurationProperties(prefix = "waker.runtime")
public record WakerRuntimeProperties(String workspaceRoot, String defaultModel, int maxConcurrentLlmCalls) {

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
    }
}
