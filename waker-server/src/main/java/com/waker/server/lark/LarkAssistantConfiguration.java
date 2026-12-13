package com.waker.server.lark;

import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.server.channel.ChannelsProperties;
import com.waker.storage.channel.ChannelRuntimeConfigRepository;
import com.waker.storage.lark.InMemoryLarkAutoReplyLogRepository;
import com.waker.storage.lark.InMemoryLarkAutoReplySettingsRepository;
import com.waker.storage.lark.JdbcLarkAutoReplyLogRepository;
import com.waker.storage.lark.JdbcLarkAutoReplySettingsRepository;
import com.waker.storage.lark.LarkAutoReplyLogRepository;
import com.waker.storage.lark.LarkAutoReplySettingsRepository;
import java.nio.file.Path;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Spring wiring for per-employee personal Feishu/Lark ({@code lark-cli}) OAuth login, message polling,
 * and 3-tier auto-reply / draft-approval assistant.
 */
@Configuration(proxyBeanMethods = false)
public class LarkAssistantConfiguration {

    @Bean
    @ConditionalOnMissingBean(LarkAutoReplySettingsRepository.class)
    public LarkAutoReplySettingsRepository larkAutoReplySettingsRepository(
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcLarkAutoReplySettingsRepository(jdbcTemplate)
                : new InMemoryLarkAutoReplySettingsRepository();
    }

    @Bean
    @ConditionalOnMissingBean(LarkAutoReplyLogRepository.class)
    public LarkAutoReplyLogRepository larkAutoReplyLogRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcLarkAutoReplyLogRepository(jdbcTemplate)
                : new InMemoryLarkAutoReplyLogRepository();
    }

    @Bean
    @ConditionalOnMissingBean(LarkCliExecutor.class)
    public LarkCliExecutor larkCliExecutor(
            @Value("${waker.lark.bin:lark-cli}") String larkBin,
            @Value("${waker.lark.profiles-dir:}") String configuredProfilesDir,
            @Value("${waker.workspace.data-dir:.waker/workspace-data}") String workspaceDataDir,
            ObjectProvider<ChannelRuntimeConfigRepository> runtimeConfigRepositoryProvider,
            ObjectProvider<ChannelsProperties> channelsPropertiesProvider) {
        Path profilesRoot = (configuredProfilesDir != null && !configuredProfilesDir.isBlank())
                ? Path.of(configuredProfilesDir.trim())
                : Path.of(workspaceDataDir).resolve("lark-profiles");
        return new LarkCliExecutor.ProcessLarkCliExecutor(
                larkBin,
                profilesRoot,
                runtimeConfigRepositoryProvider.getIfAvailable(),
                channelsPropertiesProvider.getIfAvailable());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(LarkAuthManager.class)
    public LarkAuthManager larkAuthManager(LarkCliExecutor cliExecutor) {
        return new LarkAuthManager(cliExecutor);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(LarkPersonalAssistantService.class)
    public LarkPersonalAssistantService larkPersonalAssistantService(
            LarkAutoReplySettingsRepository settingsRepo,
            LarkAutoReplyLogRepository logRepo,
            LarkCliExecutor cliExecutor,
            LarkAuthManager authManager,
            ObjectProvider<DigitalEmployeeRegistry> employeeRegistryProvider,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider,
            ObjectProvider<WakerRuntimeProperties> runtimePropertiesProvider) {
        WakerRuntimeProperties props = runtimePropertiesProvider.getIfAvailable();
        String defaultModel = props != null ? props.defaultModel() : "gpt-4o-mini";
        return new LarkPersonalAssistantService(
                settingsRepo,
                logRepo,
                cliExecutor,
                authManager,
                employeeRegistryProvider.getIfAvailable(),
                modelFactoryProvider.getIfAvailable(),
                defaultModel);
    }

    @Bean
    public ApplicationListener<ApplicationReadyEvent> larkAssistantResumeListener(
            LarkPersonalAssistantService assistantService) {
        return event -> assistantService.resumeEnabledAssistants();
    }
}
