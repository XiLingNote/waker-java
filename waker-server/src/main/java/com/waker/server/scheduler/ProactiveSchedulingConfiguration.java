package com.waker.server.scheduler;

import com.waker.common.trace.TraceContext;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.cluster.ClusterLeaseCoordinator;
import com.waker.runtime.cluster.LocalClusterLeaseCoordinator;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.scheduler.TaskSchedulerService;
import com.waker.runtime.signal.DailyBackgroundBudget;
import com.waker.runtime.signal.RelevanceGate;
import com.waker.runtime.signal.SafeHttpSignalFetcher;
import com.waker.runtime.signal.SignalFetcher;
import com.waker.runtime.signal.SignalWatcher;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.server.channel.policy.ProactiveImDispatcher;
import com.waker.storage.scheduler.InMemoryNotificationOutboxRepository;
import com.waker.storage.scheduler.InMemoryScheduledTaskRepository;
import com.waker.storage.scheduler.InMemoryScheduledTaskRunRepository;
import com.waker.storage.scheduler.JdbcNotificationOutboxRepository;
import com.waker.storage.scheduler.JdbcScheduledTaskRepository;
import com.waker.storage.scheduler.JdbcScheduledTaskRunRepository;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.scheduler.ScheduledTaskRepository;
import com.waker.storage.scheduler.ScheduledTaskRunRepository;
import com.waker.storage.signal.InMemoryProactiveDigestRepository;
import com.waker.storage.signal.InMemorySignalEventRepository;
import com.waker.storage.signal.InMemorySignalSourceRepository;
import com.waker.storage.signal.JdbcProactiveDigestRepository;
import com.waker.storage.signal.JdbcSignalEventRepository;
import com.waker.storage.signal.JdbcSignalSourceRepository;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.signal.SignalEventRepository;
import com.waker.storage.signal.SignalSourceRepository;
import io.agentscope.core.state.AgentStateStore;
import java.net.http.HttpClient;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Registers S09 scheduler, signal perception, relevance gating, and storage fallback beans without
 * modifying shared core auto-configurations or YAML profiles.
 *
 * <p>Resolves {@link JdbcTemplate} lazily via {@link ObjectProvider} inside {@code @Bean} factory
 * methods so JDBC repositories are always preferred whenever {@code JdbcTemplateAutoConfiguration}
 * registers a database template, while seamlessly falling back to thread-safe {@code InMemory*}
 * repositories in no-DB profiles.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(ProactiveProperties.class)
public class ProactiveSchedulingConfiguration {

    @Bean
    @ConditionalOnMissingBean(ScheduledTaskRepository.class)
    public ScheduledTaskRepository scheduledTaskRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcScheduledTaskRepository(jdbcTemplate)
                : new InMemoryScheduledTaskRepository();
    }

    @Bean
    @ConditionalOnMissingBean(ScheduledTaskRunRepository.class)
    public ScheduledTaskRunRepository scheduledTaskRunRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcScheduledTaskRunRepository(jdbcTemplate)
                : new InMemoryScheduledTaskRunRepository();
    }

    @Bean
    @ConditionalOnMissingBean(NotificationOutboxRepository.class)
    public NotificationOutboxRepository notificationOutboxRepository(
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcNotificationOutboxRepository(jdbcTemplate)
                : new InMemoryNotificationOutboxRepository();
    }

    @Bean
    @ConditionalOnMissingBean(SignalSourceRepository.class)
    public SignalSourceRepository signalSourceRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcSignalSourceRepository(jdbcTemplate)
                : new InMemorySignalSourceRepository();
    }

    @Bean
    @ConditionalOnMissingBean(SignalEventRepository.class)
    public SignalEventRepository signalEventRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null ? new JdbcSignalEventRepository(jdbcTemplate) : new InMemorySignalEventRepository();
    }

    @Bean
    @ConditionalOnMissingBean(ProactiveDigestRepository.class)
    public ProactiveDigestRepository proactiveDigestRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcProactiveDigestRepository(jdbcTemplate)
                : new InMemoryProactiveDigestRepository();
    }

    @Bean
    @ConditionalOnMissingBean(UrlSafetyValidator.class)
    public UrlSafetyValidator urlSafetyValidator() {
        return new UrlSafetyValidator();
    }

    @Bean
    @ConditionalOnMissingBean(SignalFetcher.class)
    public SignalFetcher signalFetcher(UrlSafetyValidator urlSafetyValidator, ProactiveProperties properties) {
        Duration timeout = Duration.ofMillis(properties.fetchTimeoutMs());
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new SafeHttpSignalFetcher(urlSafetyValidator, client, timeout, 2 * 1024 * 1024, 5);
    }

    @Bean
    @ConditionalOnMissingBean(DailyBackgroundBudget.class)
    public DailyBackgroundBudget dailyBackgroundBudget(
            ObjectProvider<Clock> clockProvider, ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return new DailyBackgroundBudget(clock);
        }
        return new DailyBackgroundBudget(clock, utcDay -> {
            Instant dayStart = utcDay.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant dayEnd = utcDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            Integer count = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*) FROM signal_events
                    WHERE processed_at >= ? AND processed_at < ?
                      AND gate_decision IN ('trigger', 'skip', 'error')
                    """,
                    Integer.class,
                    Timestamp.from(dayStart),
                    Timestamp.from(dayEnd));
            return count == null ? 0 : count;
        });
    }

    @Bean
    @ConditionalOnMissingBean(RelevanceGate.class)
    public RelevanceGate relevanceGate(
            SignalEventRepository signalEventRepository,
            ProactiveDigestRepository proactiveDigestRepository,
            NotificationOutboxRepository notificationOutboxRepository,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider,
            ObjectProvider<DigitalEmployeeAgentFactory> agentFactoryProvider,
            ObjectProvider<AgentStateStore> stateStoreProvider,
            DailyBackgroundBudget dailyBackgroundBudget,
            ProactiveProperties properties,
            ObjectProvider<Clock> clockProvider) {
        return new RelevanceGate(
                signalEventRepository,
                proactiveDigestRepository,
                notificationOutboxRepository,
                modelFactoryProvider.getIfAvailable(),
                agentFactoryProvider.getIfAvailable(),
                stateStoreProvider.getIfAvailable(),
                dailyBackgroundBudget,
                properties.relevanceThreshold(),
                properties.dailyBudgetLimit(),
                properties.defaultModel(),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnMissingBean(SignalWatcher.class)
    public SignalWatcher signalWatcher(
            SignalSourceRepository signalSourceRepository,
            SignalEventRepository signalEventRepository,
            SignalFetcher signalFetcher,
            RelevanceGate relevanceGate,
            ObjectProvider<Clock> clockProvider) {
        return new SignalWatcher(
                signalSourceRepository,
                signalEventRepository,
                signalFetcher,
                relevanceGate,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(TaskSchedulerService.class)
    public TaskSchedulerService taskSchedulerService(
            ScheduledTaskRepository scheduledTaskRepository,
            ScheduledTaskRunRepository scheduledTaskRunRepository,
            NotificationOutboxRepository notificationOutboxRepository,
            ObjectProvider<DigitalEmployeeAgentFactory> agentFactoryProvider,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider,
            ObjectProvider<ProactiveImDispatcher> proactiveImDispatcherProvider,
            ProactiveProperties properties) {
        return new TaskSchedulerService(
                scheduledTaskRepository,
                scheduledTaskRunRepository,
                notificationOutboxRepository,
                agentFactoryProvider.getIfAvailable(),
                modelFactoryProvider.getIfAvailable(),
                properties.defaultEmployeeId(),
                properties.defaultModel(),
                limit -> {
                    ProactiveImDispatcher imDispatcher = proactiveImDispatcherProvider.getIfAvailable();
                    if (imDispatcher == null) {
                        return new TaskSchedulerService.OutboxDispatchResult(0, 0, 0);
                    }
                    ProactiveImDispatcher.DispatchResult r = imDispatcher.dispatchPendingOutbox(limit);
                    return new TaskSchedulerService.OutboxDispatchResult(
                            r.processedCount(), r.sentCount(), r.failedCount());
                });
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(
            prefix = "waker.proactive",
            name = "scheduler-enabled",
            havingValue = "true",
            matchIfMissing = true)
    static class BackgroundPollingConfiguration {

        @Bean
        ProactiveBackgroundPoller proactiveBackgroundPoller(
                TaskSchedulerService taskSchedulerService,
                SignalWatcher signalWatcher,
                ObjectProvider<ProactiveImDispatcher> proactiveImDispatcherProvider,
                ObjectProvider<ClusterLeaseCoordinator> leaseCoordinatorProvider,
                ProactiveProperties properties) {
            Duration leaseTtl = Duration.ofMillis(Math.max(properties.pollIntervalMs() * 2L, 15_000L));
            return new ProactiveBackgroundPoller(
                    taskSchedulerService,
                    signalWatcher,
                    proactiveImDispatcherProvider.getIfAvailable(),
                    leaseCoordinatorProvider.getIfAvailable(LocalClusterLeaseCoordinator::new),
                    leaseTtl);
        }
    }

    /**
     * Background scheduler poller activated only when {@code waker.proactive.scheduler-enabled=true}.
     * Coordinates via {@link ClusterLeaseCoordinator} so multi-replica HA deployments elect a single active poller.
     */
    static final class ProactiveBackgroundPoller {

        private static final Logger log = LoggerFactory.getLogger(ProactiveBackgroundPoller.class);
        static final String LEASE_DUE_TASKS = "scheduler:due-tasks";
        static final String LEASE_SIGNAL_WATCHER = "proactive:signal-watcher";
        static final String LEASE_OUTBOX_DISPATCH = "proactive:outbox-dispatch";

        private final TaskSchedulerService taskSchedulerService;
        private final SignalWatcher signalWatcher;
        private final ProactiveImDispatcher proactiveImDispatcher;
        private final ClusterLeaseCoordinator leaseCoordinator;
        private final Duration leaseTtl;

        ProactiveBackgroundPoller(
                TaskSchedulerService taskSchedulerService,
                SignalWatcher signalWatcher,
                ProactiveImDispatcher proactiveImDispatcher,
                ClusterLeaseCoordinator leaseCoordinator,
                Duration leaseTtl) {
            this.taskSchedulerService = taskSchedulerService;
            this.signalWatcher = signalWatcher;
            this.proactiveImDispatcher = proactiveImDispatcher;
            this.leaseCoordinator = leaseCoordinator != null ? leaseCoordinator : new LocalClusterLeaseCoordinator();
            this.leaseTtl = leaseTtl != null ? leaseTtl : Duration.ofSeconds(60);
        }

        @Scheduled(
                initialDelayString = "${waker.proactive.initial-delay-ms:5000}",
                fixedDelayString = "${waker.proactive.poll-interval-ms:30000}")
        void poll() {
            try (TraceContext.Scope ignored =
                    TraceContext.newTrace("system-proactive").openScope()) {
                try {
                    leaseCoordinator.runIfLeader(
                            LEASE_DUE_TASKS,
                            leaseTtl,
                            () -> taskSchedulerService.pollAndExecuteDueTasks(Instant.now()));
                } catch (Exception ex) {
                    log.error("Scheduled task polling error", ex);
                }
                try {
                    leaseCoordinator.runIfLeader(LEASE_SIGNAL_WATCHER, leaseTtl, signalWatcher::pollAllEnabled);
                } catch (Exception ex) {
                    log.error("Signal watcher polling error", ex);
                }
                try {
                    leaseCoordinator.runIfLeader(LEASE_OUTBOX_DISPATCH, leaseTtl, () -> {
                        if (proactiveImDispatcher != null) {
                            proactiveImDispatcher.dispatchPendingOutbox(50);
                        } else {
                            taskSchedulerService.dispatchPendingOutbox(50);
                        }
                    });
                } catch (Exception ex) {
                    log.error("Notification outbox dispatch error", ex);
                }
            }
        }
    }
}
