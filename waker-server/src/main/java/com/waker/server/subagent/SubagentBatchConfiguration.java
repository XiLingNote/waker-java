package com.waker.server.subagent;

import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.subagent.SubagentBatchService;
import com.waker.storage.subagent.InMemorySubagentBatchRepository;
import com.waker.storage.subagent.JdbcSubagentBatchRepository;
import com.waker.storage.subagent.SubagentBatchRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Registers {@link SubagentBatchRepository} (JDBC with InMemory fallback) and
 * virtual-thread {@link SubagentBatchService}.
 */
@Configuration(proxyBeanMethods = false)
public class SubagentBatchConfiguration {

    @Bean
    @ConditionalOnMissingBean(SubagentBatchRepository.class)
    public SubagentBatchRepository subagentBatchRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcSubagentBatchRepository(jdbcTemplate)
                : new InMemorySubagentBatchRepository();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(SubagentBatchService.class)
    public SubagentBatchService subagentBatchService(
            SubagentBatchRepository subagentBatchRepository,
            ObjectProvider<DigitalEmployeeAgentFactory> agentFactoryProvider,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider,
            ObjectProvider<WakerRuntimeProperties> runtimePropertiesProvider) {
        WakerRuntimeProperties runtimeProps =
                runtimePropertiesProvider.getIfAvailable(WakerRuntimeProperties::defaults);
        return new SubagentBatchService(
                subagentBatchRepository,
                agentFactoryProvider.getIfAvailable(),
                modelFactoryProvider.getIfAvailable(),
                "general-assistant",
                runtimeProps.defaultModel());
    }
}
