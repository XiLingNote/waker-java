package com.waker.runtime.agui;

import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import io.agentscope.core.agui.registry.AguiAgentRegistry;
import io.agentscope.spring.boot.agui.common.AguiAgentRegistryCustomizer;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bridges {@link DigitalEmployeeRegistry} and {@link DigitalEmployeeAgentFactory} into AgentScope's
 * {@link AguiAgentRegistry} so every enabled digital employee is automatically addressable over AG-UI
 * ({@code /agui/run/{employeeId}}, {@code X-Agent-Id}, or {@code forwardedProps.agentId}).
 */
public final class DigitalEmployeeAguiRegistrar implements AguiAgentRegistryCustomizer {

    private static final Logger log = LoggerFactory.getLogger(DigitalEmployeeAguiRegistrar.class);
    private static final String DEFAULT_ALIAS = "default";

    private final DigitalEmployeeRegistry employeeRegistry;
    private final DigitalEmployeeAgentFactory agentFactory;
    private final ReentrantLock syncLock = new ReentrantLock();
    private final Set<String> registeredIds = new HashSet<>();

    private volatile AguiAgentRegistry aguiRegistry;

    public DigitalEmployeeAguiRegistrar(
            DigitalEmployeeRegistry employeeRegistry, DigitalEmployeeAgentFactory agentFactory) {
        this.employeeRegistry = Objects.requireNonNull(employeeRegistry, "employeeRegistry must not be null");
        this.agentFactory = Objects.requireNonNull(agentFactory, "agentFactory must not be null");
    }

    @Override
    public void customize(AguiAgentRegistry registry) {
        this.aguiRegistry = Objects.requireNonNull(registry, "registry must not be null");
        sync();
    }

    /**
     * Synchronize enabled digital employees from {@link DigitalEmployeeRegistry} into the bound
     * {@link AguiAgentRegistry}, registering new/updated employees and removing disabled or deleted ones.
     */
    public void sync() {
        AguiAgentRegistry registry = this.aguiRegistry;
        if (registry == null) {
            return;
        }
        syncLock.lock();
        try {
            List<DigitalEmployeeProfile> enabledEmployees = employeeRegistry.findEnabled();
            Set<String> targetIds = new HashSet<>();

            for (DigitalEmployeeProfile profile : enabledEmployees) {
                String employeeId = profile.employeeId();
                registry.registerFactory(employeeId, () -> agentFactory.getOrCreateAgent(employeeId));
                targetIds.add(employeeId);
            }

            String defaultEmployeeId = employeeRegistry.defaultEmployeeId();
            if (targetIds.contains(defaultEmployeeId) && !targetIds.contains(DEFAULT_ALIAS)) {
                registry.registerFactory(DEFAULT_ALIAS, () -> agentFactory.getOrCreateAgent(defaultEmployeeId));
                targetIds.add(DEFAULT_ALIAS);
            }

            for (String previousId : Set.copyOf(registeredIds)) {
                if (!targetIds.contains(previousId)) {
                    registry.unregister(previousId);
                    if (!DEFAULT_ALIAS.equals(previousId)) {
                        agentFactory.evictAgent(previousId);
                    }
                    registeredIds.remove(previousId);
                }
            }
            registeredIds.addAll(targetIds);

            log.info("Synchronized {} AG-UI agent registrations: {}", targetIds.size(), targetIds);
        } finally {
            syncLock.unlock();
        }
    }

    public Set<String> registeredAgentIds() {
        syncLock.lock();
        try {
            return Set.copyOf(registeredIds);
        } finally {
            syncLock.unlock();
        }
    }
}
