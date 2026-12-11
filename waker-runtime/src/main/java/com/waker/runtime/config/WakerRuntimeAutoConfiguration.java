package com.waker.runtime.config;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.agui.DigitalEmployeeAguiRegistrar;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.llm.DefaultWakerLlmModelFactory;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.LlmRequestBodySanitizer;
import com.waker.runtime.llm.SanitizingHttpTransport;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.spring.boot.agui.common.AguiAgentRegistryAutoConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration wiring Waker's LiteLLM-compatible model pipeline, priority concurrency limiter,
 * {@link DigitalEmployeeAgentFactory}, optional AgentScope Studio lifecycle, and AG-UI agent registration.
 */
@AutoConfiguration(before = AguiAgentRegistryAutoConfiguration.class)
@EnableConfigurationProperties(WakerRuntimeProperties.class)
public class WakerRuntimeAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public PriorityLlmLimiter priorityLlmLimiter(WakerRuntimeProperties properties) {
        return new PriorityLlmLimiter(properties.maxConcurrentLlmCalls());
    }

    @Bean
    @ConditionalOnMissingBean
    public LlmRequestBodySanitizer llmRequestBodySanitizer(WakerRuntimeProperties properties) {
        return new LlmRequestBodySanitizer(properties.llm().isStripReasoningEffort());
    }

    @Bean
    @ConditionalOnMissingBean
    public LlmMetricsRecorder llmMetricsRecorder(
            PriorityLlmLimiter limiter, ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new LlmMetricsRecorder(limiter, meterRegistryProvider.getIfAvailable());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(name = "wakerLlmHttpTransport")
    public HttpTransport wakerLlmHttpTransport(LlmRequestBodySanitizer sanitizer) {
        return new SanitizingHttpTransport(OkHttpTransport.builder().build(), sanitizer);
    }

    @Bean
    @ConditionalOnMissingBean(WakerLlmModelFactory.class)
    public WakerLlmModelFactory wakerLlmModelFactory(
            WakerRuntimeProperties properties,
            PriorityLlmLimiter limiter,
            HttpTransport wakerLlmHttpTransport,
            LlmMetricsRecorder metricsRecorder) {
        return new DefaultWakerLlmModelFactory(properties, limiter, wakerLlmHttpTransport, metricsRecorder);
    }

    @Bean
    @ConditionalOnMissingBean
    public AgentScopeStudioLifecycle agentScopeStudioLifecycle(WakerRuntimeProperties properties) {
        return new AgentScopeStudioLifecycle(properties.studio());
    }

    @Bean
    @ConditionalOnMissingBean(AgentStateStore.class)
    public AgentStateStore agentStateStore() {
        return new InMemoryAgentStateStore();
    }

    @Bean
    @ConditionalOnMissingBean(DigitalEmployeeRegistry.class)
    public DigitalEmployeeRegistry digitalEmployeeRegistry() {
        return new InMemoryDigitalEmployeeRegistry();
    }

    @Bean
    @ConditionalOnMissingBean
    public DigitalEmployeeAgentFactory digitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore agentStateStore,
            AgentScopeStudioLifecycle studioLifecycle) {
        return new DigitalEmployeeAgentFactory(
                employeeRegistry, modelFactory, properties, agentStateStore, studioLifecycle);
    }

    @Bean
    @ConditionalOnMissingBean
    public DigitalEmployeeAguiRegistrar digitalEmployeeAguiRegistrar(
            DigitalEmployeeRegistry employeeRegistry, DigitalEmployeeAgentFactory agentFactory) {
        return new DigitalEmployeeAguiRegistrar(employeeRegistry, agentFactory);
    }
}
