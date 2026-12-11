package com.waker.runtime.config;

import com.waker.common.limiter.PriorityLlmLimiter;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration wiring AgentScope runtime dependencies and priority LLM limiter.
 */
@AutoConfiguration
@EnableConfigurationProperties(WakerRuntimeProperties.class)
public class WakerRuntimeAutoConfiguration {

    @Bean
    public PriorityLlmLimiter priorityLlmLimiter(WakerRuntimeProperties properties) {
        return new PriorityLlmLimiter(properties.maxConcurrentLlmCalls());
    }
}
