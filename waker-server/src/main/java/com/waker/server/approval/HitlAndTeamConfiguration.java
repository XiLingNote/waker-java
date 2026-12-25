package com.waker.server.approval;

import com.waker.common.trace.TraceContext;
import com.waker.storage.approval.InMemoryToolApprovalRepository;
import com.waker.storage.approval.JdbcToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRepository;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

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

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(
            prefix = "waker.proactive",
            name = "scheduler-enabled",
            havingValue = "true",
            matchIfMissing = true)
    static class HitlApprovalExpirationConfiguration {

        @Bean
        HitlApprovalExpirationPoller hitlApprovalExpirationPoller(ToolApprovalRepository toolApprovalRepository) {
            return new HitlApprovalExpirationPoller(toolApprovalRepository);
        }
    }

    static final class HitlApprovalExpirationPoller {

        private static final Logger log = LoggerFactory.getLogger(HitlApprovalExpirationPoller.class);
        private final ToolApprovalRepository approvalRepository;

        HitlApprovalExpirationPoller(ToolApprovalRepository approvalRepository) {
            this.approvalRepository = approvalRepository;
        }

        @Scheduled(
                initialDelayString = "${waker.hitl.expiration-initial-delay-ms:15000}",
                fixedDelayString = "${waker.hitl.expiration-scan-interval-ms:60000}")
        void expireStaleApprovals() {
            try (TraceContext.Scope ignored =
                    TraceContext.newTrace("system-hitl-expiry").openScope()) {
                int expired = approvalRepository.markExpired(Instant.now());
                if (expired > 0) {
                    log.info("Expired {} stale pending HITL tool approval requests", expired);
                }
            } catch (Exception ex) {
                log.warn("HITL approval expiration scan error: {}", ex.getMessage());
            }
        }
    }
}
