package com.waker.server.approval;

import com.waker.storage.approval.InMemoryToolApprovalRepository;
import com.waker.storage.approval.JdbcToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Registers storage fallback wiring for HITL tool approvals without modifying shared core auto-configurations.
 * Prefers {@link JdbcToolApprovalRepository} whenever a {@link JdbcTemplate} is present and falls back
 * to {@link InMemoryToolApprovalRepository} in no-DB profiles.
 */
@Configuration(proxyBeanMethods = false)
public class HitlAndTeamConfiguration {

    @Bean
    @ConditionalOnMissingBean(ToolApprovalRepository.class)
    public ToolApprovalRepository toolApprovalRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcToolApprovalRepository(jdbcTemplate)
                : new InMemoryToolApprovalRepository();
    }
}
