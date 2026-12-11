package com.waker.runtime.config;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.agui.DigitalEmployeeAguiRegistrar;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.employee.PersistentDigitalEmployeeRegistry;
import com.waker.runtime.llm.DefaultWakerLlmModelFactory;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.LlmRequestBodySanitizer;
import com.waker.runtime.llm.SanitizingHttpTransport;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.state.RedisAgentStateStore;
import com.waker.runtime.state.SpringDataRedisStateClient;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import com.waker.storage.config.WakerStorageAutoConfiguration;
import com.waker.storage.employee.DigitalEmployeeRepository;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.spring.boot.agui.common.AguiAgentRegistryAutoConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.util.Locale;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Auto-configuration wiring Waker's LiteLLM-compatible model pipeline, priority concurrency limiter,
 * configurable {@link AgentStateStore} ({@code memory} | {@code redis} | {@code file}),
 * persistent or in-memory {@link DigitalEmployeeRegistry}, {@link DigitalEmployeeAgentFactory},
 * optional AgentScope Studio lifecycle, and AG-UI agent registration.
 */
@AutoConfiguration(
        before = AguiAgentRegistryAutoConfiguration.class,
        after = WakerStorageAutoConfiguration.class,
        afterName = "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration")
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
    public AgentStateStore agentStateStore(
            WakerRuntimeProperties properties, ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        WakerRuntimeProperties.StateStoreProperties storeProps = properties.stateStore();
        String type = storeProps.type().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "memory" -> new InMemoryAgentStateStore();
            case "file" -> new JsonFileAgentStateStore(
                    Path.of(storeProps.fileRoot()).toAbsolutePath().normalize());
            case "redis" -> {
                StringRedisTemplate redisTemplate = redisTemplateProvider.getIfAvailable();
                if (redisTemplate == null) {
                    throw new IllegalStateException(
                            "waker.runtime.state-store.type=redis requires a configured StringRedisTemplate "
                                    + "(configure spring.data.redis.* and enable RedisAutoConfiguration)");
                }
                yield new RedisAgentStateStore(
                        new SpringDataRedisStateClient(redisTemplate, storeProps.keyPrefix()), storeProps.ttlSeconds());
            }
            default -> throw new IllegalArgumentException("Unsupported waker.runtime.state-store.type: "
                    + storeProps.type() + " (supported values: memory, redis, file)");
        };
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(DigitalEmployeeRepository.class)
    static class PersistentDigitalEmployeeRegistryConfiguration {

        @Bean
        @ConditionalOnMissingBean(DigitalEmployeeRegistry.class)
        DigitalEmployeeRegistry persistentDigitalEmployeeRegistry(DigitalEmployeeRepository repository) {
            return new PersistentDigitalEmployeeRegistry(repository);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(DigitalEmployeeRepository.class)
    static class InMemoryDigitalEmployeeRegistryConfiguration {

        @Bean
        @ConditionalOnMissingBean(DigitalEmployeeRegistry.class)
        DigitalEmployeeRegistry inMemoryDigitalEmployeeRegistry() {
            return new InMemoryDigitalEmployeeRegistry();
        }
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
