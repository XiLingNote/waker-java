package com.waker.server.dws;

import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.sandbox.DwsUserProfileEnvProvider;
import com.waker.storage.dws.DwsAutoReplyLogRepository;
import com.waker.storage.dws.DwsAutoReplySettingsRepository;
import com.waker.storage.dws.InMemoryDwsAutoReplyLogRepository;
import com.waker.storage.dws.InMemoryDwsAutoReplySettingsRepository;
import com.waker.storage.dws.JdbcDwsAutoReplyLogRepository;
import com.waker.storage.dws.JdbcDwsAutoReplySettingsRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Spring wiring for per-employee personal DingTalk (dws) device login, message takeover, and auto-reply assistant.
 */
@Configuration(proxyBeanMethods = false)
public class DwsAssistantConfiguration {

    @Bean
    @ConditionalOnMissingBean(DwsAutoReplySettingsRepository.class)
    public DwsAutoReplySettingsRepository dwsAutoReplySettingsRepository(
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcDwsAutoReplySettingsRepository(jdbcTemplate)
                : new InMemoryDwsAutoReplySettingsRepository();
    }

    @Bean
    @ConditionalOnMissingBean(DwsAutoReplyLogRepository.class)
    public DwsAutoReplyLogRepository dwsAutoReplyLogRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcDwsAutoReplyLogRepository(jdbcTemplate)
                : new InMemoryDwsAutoReplyLogRepository();
    }

    @Bean
    @ConditionalOnMissingBean(DwsCliExecutor.class)
    public DwsCliExecutor dwsCliExecutor(DwsUserProfileEnvProvider envProvider) {
        return new DwsCliExecutor.ProcessDwsCliExecutor(envProvider);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(DwsDeviceLoginManager.class)
    public DwsDeviceLoginManager dwsDeviceLoginManager(DwsCliExecutor cliExecutor) {
        return new DwsDeviceLoginManager(cliExecutor);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(DwsPersonalAssistantService.class)
    public DwsPersonalAssistantService dwsPersonalAssistantService(
            DwsAutoReplySettingsRepository settingsRepo,
            DwsAutoReplyLogRepository logRepo,
            DwsCliExecutor cliExecutor,
            ObjectProvider<DigitalEmployeeRegistry> employeeRegistryProvider,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider,
            ObjectProvider<WakerRuntimeProperties> runtimePropertiesProvider) {
        WakerRuntimeProperties props = runtimePropertiesProvider.getIfAvailable();
        String defaultModel = props != null ? props.defaultModel() : "gpt-4o-mini";
        return new DwsPersonalAssistantService(
                settingsRepo,
                logRepo,
                cliExecutor,
                employeeRegistryProvider.getIfAvailable(),
                modelFactoryProvider.getIfAvailable(),
                defaultModel);
    }

    @Bean
    public ApplicationListener<ApplicationReadyEvent> dwsAssistantResumeListener(
            DwsPersonalAssistantService assistantService) {
        return event -> assistantService.resumeEnabledAssistants();
    }
}
