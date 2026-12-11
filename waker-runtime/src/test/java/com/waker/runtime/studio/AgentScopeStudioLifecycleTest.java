package com.waker.runtime.studio;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.runtime.config.WakerRuntimeProperties;
import org.junit.jupiter.api.Test;

class AgentScopeStudioLifecycleTest {

    @Test
    void remainsInactiveAndProvidesNoHookWhenDisabled() {
        WakerRuntimeProperties.StudioProperties disabled = WakerRuntimeProperties.StudioProperties.defaults();
        AgentScopeStudioLifecycle lifecycle = new AgentScopeStudioLifecycle(disabled);

        lifecycle.afterPropertiesSet();

        assertFalse(lifecycle.isEnabled());
        assertFalse(lifecycle.isActive());
        assertTrue(lifecycle.messageHook().isEmpty());

        lifecycle.destroy();
    }
}
