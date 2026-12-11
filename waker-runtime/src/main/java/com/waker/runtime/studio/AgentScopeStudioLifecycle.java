package com.waker.runtime.studio;

import com.waker.runtime.config.WakerRuntimeProperties;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.studio.StudioClient;
import io.agentscope.core.studio.StudioManager;
import io.agentscope.core.studio.StudioMessageHook;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

/**
 * Optional lifecycle coordinator for AgentScope Studio tracing and message forwarding.
 * Disabled by default; failures connecting to Studio are logged without failing application startup.
 */
public final class AgentScopeStudioLifecycle implements InitializingBean, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(AgentScopeStudioLifecycle.class);
    private static final Duration INIT_TIMEOUT = Duration.ofSeconds(5);

    private final WakerRuntimeProperties.StudioProperties properties;
    private final AtomicBoolean active = new AtomicBoolean(false);

    public AgentScopeStudioLifecycle(WakerRuntimeProperties.StudioProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        initializeIfEnabled();
    }

    public void initializeIfEnabled() {
        if (!properties.enabled() || !active.compareAndSet(false, true)) {
            return;
        }
        try {
            StudioManager.Builder builder = StudioManager.init()
                    .studioUrl(properties.studioUrl())
                    .project(properties.project())
                    .runName(properties.runName())
                    .maxRetries(properties.maxRetries())
                    .reconnectAttempts(properties.reconnectAttempts());
            if (properties.tracingUrl() != null && !properties.tracingUrl().isBlank()) {
                builder.tracingUrl(properties.tracingUrl());
            }
            builder.initialize().block(INIT_TIMEOUT);
            log.info(
                    "AgentScope Studio initialized (studioUrl={}, project={}, runName={})",
                    properties.studioUrl(),
                    properties.project(),
                    properties.runName());
        } catch (Exception ex) {
            active.set(false);
            log.warn(
                    "Failed to initialize AgentScope Studio at {} (continuing without Studio): {}",
                    properties.studioUrl(),
                    ex.getMessage());
        }
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    public boolean isActive() {
        return active.get() && StudioManager.isInitialized();
    }

    public Optional<Hook> messageHook() {
        if (!isActive()) {
            return Optional.empty();
        }
        StudioClient client = StudioManager.getClient();
        if (client == null) {
            return Optional.empty();
        }
        return Optional.of(new StudioMessageHook(client));
    }

    @Override
    public void destroy() {
        if (active.compareAndSet(true, false) && StudioManager.isInitialized()) {
            try {
                StudioManager.shutdown();
            } catch (Exception ex) {
                log.warn("Error shutting down AgentScope Studio: {}", ex.getMessage());
            }
        }
    }
}
