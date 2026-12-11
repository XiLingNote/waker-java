package com.waker.server.scheduler;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for Waker's proactive scheduler, signal watcher, and background
 * relevance gating ({@code waker.proactive.*}).
 */
@ConfigurationProperties(prefix = "waker.proactive")
public record ProactiveProperties(
        Boolean schedulerEnabled,
        Long pollIntervalMs,
        Double relevanceThreshold,
        Integer dailyBudgetLimit,
        Long fetchTimeoutMs,
        String defaultModel,
        String defaultEmployeeId) {

    public ProactiveProperties {
        if (schedulerEnabled == null) {
            schedulerEnabled = Boolean.FALSE;
        }
        if (pollIntervalMs == null || pollIntervalMs < 100L) {
            pollIntervalMs = 30_000L;
        }
        if (relevanceThreshold == null || relevanceThreshold < 0.0 || relevanceThreshold > 1.0) {
            relevanceThreshold = 0.65;
        }
        if (dailyBudgetLimit == null || dailyBudgetLimit < 0) {
            dailyBudgetLimit = 200;
        }
        if (fetchTimeoutMs == null || fetchTimeoutMs < 100L) {
            fetchTimeoutMs = 10_000L;
        }
        if (defaultModel != null && defaultModel.isBlank()) {
            defaultModel = null;
        }
        if (defaultEmployeeId == null || defaultEmployeeId.isBlank()) {
            defaultEmployeeId = "general-assistant";
        }
    }

    public boolean isSchedulerEnabled() {
        return Boolean.TRUE.equals(schedulerEnabled);
    }

    public static ProactiveProperties defaults() {
        return new ProactiveProperties(false, 30_000L, 0.65, 200, 10_000L, null, "general-assistant");
    }
}
