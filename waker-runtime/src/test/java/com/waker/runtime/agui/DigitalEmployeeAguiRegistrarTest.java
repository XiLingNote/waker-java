package com.waker.runtime.agui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import io.agentscope.core.agui.registry.AguiAgentRegistry;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class DigitalEmployeeAguiRegistrarTest {

    @TempDir
    Path tempDir;

    @Test
    void registersEnabledEmployeesAndSyncsDynamicChanges() {
        InMemoryDigitalEmployeeRegistry employeeRegistry = new InMemoryDigitalEmployeeRegistry();
        employeeRegistry.save(DigitalEmployeeProfile.builder()
                .employeeId("inactive-worker")
                .enabled(false)
                .build());

        WakerRuntimeProperties properties = new WakerRuntimeProperties(tempDir.toString(), "test-model", 2);
        WakerLlmModelFactory stubFactory = modelName -> new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.empty();
            }

            @Override
            public String getModelName() {
                return "test-model";
            }
        };

        try (DigitalEmployeeAgentFactory agentFactory = new DigitalEmployeeAgentFactory(
                employeeRegistry,
                stubFactory,
                properties,
                new InMemoryAgentStateStore(),
                new AgentScopeStudioLifecycle(properties.studio()))) {
            AguiAgentRegistry aguiRegistry = new AguiAgentRegistry();
            DigitalEmployeeAguiRegistrar registrar = new DigitalEmployeeAguiRegistrar(employeeRegistry, agentFactory);
            registrar.customize(aguiRegistry);

            assertTrue(aguiRegistry.hasAgent("general-assistant"));
            assertTrue(aguiRegistry.hasAgent("research-analyst"));
            assertTrue(aguiRegistry.hasAgent("ops-oncall"));
            assertTrue(aguiRegistry.hasAgent("default"));
            assertFalse(aguiRegistry.hasAgent("inactive-worker"));
            assertEquals(
                    "Research Analyst",
                    aguiRegistry.getAgent("research-analyst").orElseThrow().getName());

            // Dynamically add a new employee and disable ops-oncall
            employeeRegistry.save(DigitalEmployeeProfile.builder()
                    .employeeId("product-pm")
                    .name("Product PM")
                    .enabled(true)
                    .build());
            employeeRegistry.save(employeeRegistry.findById("ops-oncall").orElseThrow().toBuilder()
                    .enabled(false)
                    .build());

            registrar.sync();

            assertTrue(aguiRegistry.hasAgent("product-pm"));
            assertFalse(aguiRegistry.hasAgent("ops-oncall"));
        }
    }
}
