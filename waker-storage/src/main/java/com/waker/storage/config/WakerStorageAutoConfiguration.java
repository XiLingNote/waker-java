package com.waker.storage.config;

import com.waker.storage.approval.JdbcToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRepository;
import com.waker.storage.channel.ChannelConnectCodeRepository;
import com.waker.storage.channel.ChannelConnectionRepository;
import com.waker.storage.channel.ChannelThreadBindingRepository;
import com.waker.storage.channel.JdbcChannelConnectCodeRepository;
import com.waker.storage.channel.JdbcChannelConnectionRepository;
import com.waker.storage.channel.JdbcChannelThreadBindingRepository;
import com.waker.storage.employee.DigitalEmployeeRepository;
import com.waker.storage.employee.JdbcDigitalEmployeeRepository;
import com.waker.storage.feedback.JdbcRunFeedbackRepository;
import com.waker.storage.feedback.RunFeedbackRepository;
import com.waker.storage.memory.JdbcMemoryRepository;
import com.waker.storage.memory.MemoryRepository;
import com.waker.storage.project.JdbcProjectDocumentRepository;
import com.waker.storage.project.JdbcProjectRepository;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.run.InMemoryRunRepository;
import com.waker.storage.run.JdbcRunRepository;
import com.waker.storage.run.RunRepository;
import com.waker.storage.scheduler.JdbcNotificationOutboxRepository;
import com.waker.storage.scheduler.JdbcScheduledTaskRepository;
import com.waker.storage.scheduler.JdbcScheduledTaskRunRepository;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.scheduler.ScheduledTaskRepository;
import com.waker.storage.scheduler.ScheduledTaskRunRepository;
import com.waker.storage.share.JdbcThreadShareRepository;
import com.waker.storage.share.ThreadShareRepository;
import com.waker.storage.signal.JdbcProactiveDigestRepository;
import com.waker.storage.signal.JdbcSignalEventRepository;
import com.waker.storage.signal.JdbcSignalSourceRepository;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.signal.SignalEventRepository;
import com.waker.storage.signal.SignalSourceRepository;
import com.waker.storage.subagent.InMemorySubagentBatchRepository;
import com.waker.storage.subagent.JdbcSubagentBatchRepository;
import com.waker.storage.subagent.SubagentBatchRepository;
import com.waker.storage.thread.JdbcThreadMetaRepository;
import com.waker.storage.thread.ThreadMetaRepository;
import com.waker.storage.user.InMemoryPatRepository;
import com.waker.storage.user.InMemoryUserRepository;
import com.waker.storage.user.JdbcPatRepository;
import com.waker.storage.user.JdbcUserRepository;
import com.waker.storage.user.PatRepository;
import com.waker.storage.user.UserRepository;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Auto-configuration registering PostgreSQL/JDBC storage repositories when a {@link JdbcTemplate} is available,
 * and falling back to thread-safe in-memory user/PAT repositories in lightweight no-database test profiles.
 */
@AutoConfiguration(
        after = JdbcTemplateAutoConfiguration.class,
        afterName = "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration")
public class WakerStorageAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(JdbcTemplate.class)
    static class JdbcStorageConfiguration {

        @Bean
        @ConditionalOnMissingBean(UserRepository.class)
        UserRepository jdbcUserRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcUserRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(PatRepository.class)
        PatRepository jdbcPatRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcPatRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(DigitalEmployeeRepository.class)
        DigitalEmployeeRepository jdbcDigitalEmployeeRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcDigitalEmployeeRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(SignalSourceRepository.class)
        SignalSourceRepository jdbcSignalSourceRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcSignalSourceRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(SignalEventRepository.class)
        SignalEventRepository jdbcSignalEventRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcSignalEventRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ProactiveDigestRepository.class)
        ProactiveDigestRepository jdbcProactiveDigestRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcProactiveDigestRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ProjectRepository.class)
        ProjectRepository jdbcProjectRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcProjectRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ProjectDocumentRepository.class)
        ProjectDocumentRepository jdbcProjectDocumentRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcProjectDocumentRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(MemoryRepository.class)
        MemoryRepository jdbcMemoryRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcMemoryRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ThreadMetaRepository.class)
        ThreadMetaRepository jdbcThreadMetaRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcThreadMetaRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(RunRepository.class)
        RunRepository jdbcRunRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcRunRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ToolApprovalRepository.class)
        ToolApprovalRepository jdbcToolApprovalRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcToolApprovalRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ThreadShareRepository.class)
        ThreadShareRepository jdbcThreadShareRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcThreadShareRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(RunFeedbackRepository.class)
        RunFeedbackRepository jdbcRunFeedbackRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcRunFeedbackRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ScheduledTaskRepository.class)
        ScheduledTaskRepository jdbcScheduledTaskRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcScheduledTaskRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ScheduledTaskRunRepository.class)
        ScheduledTaskRunRepository jdbcScheduledTaskRunRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcScheduledTaskRunRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(NotificationOutboxRepository.class)
        NotificationOutboxRepository jdbcNotificationOutboxRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcNotificationOutboxRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ChannelThreadBindingRepository.class)
        ChannelThreadBindingRepository jdbcChannelThreadBindingRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcChannelThreadBindingRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ChannelConnectionRepository.class)
        ChannelConnectionRepository jdbcChannelConnectionRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcChannelConnectionRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(ChannelConnectCodeRepository.class)
        ChannelConnectCodeRepository jdbcChannelConnectCodeRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcChannelConnectCodeRepository(jdbcTemplate);
        }

        @Bean
        @ConditionalOnMissingBean(SubagentBatchRepository.class)
        SubagentBatchRepository jdbcSubagentBatchRepository(JdbcTemplate jdbcTemplate) {
            return new JdbcSubagentBatchRepository(jdbcTemplate);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(JdbcTemplate.class)
    static class InMemoryFallbackStorageConfiguration {

        @Bean
        @ConditionalOnMissingBean(UserRepository.class)
        UserRepository inMemoryUserRepository() {
            return new InMemoryUserRepository();
        }

        @Bean
        @ConditionalOnMissingBean(PatRepository.class)
        PatRepository inMemoryPatRepository() {
            return new InMemoryPatRepository();
        }

        @Bean
        @ConditionalOnMissingBean(RunRepository.class)
        RunRepository inMemoryRunRepository() {
            return new InMemoryRunRepository();
        }

        @Bean
        @ConditionalOnMissingBean(SubagentBatchRepository.class)
        SubagentBatchRepository inMemorySubagentBatchRepository() {
            return new InMemorySubagentBatchRepository();
        }
    }
}
