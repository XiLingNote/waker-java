package com.waker.server.channel;

import com.waker.common.trace.TraceContext;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.cluster.ClusterLeaseCoordinator;
import com.waker.runtime.cluster.LocalClusterLeaseCoordinator;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.hitl.HitlExecutionService;
import com.waker.server.auth.AuthProperties;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.core.ChannelService;
import com.waker.server.channel.dingtalk.DingTalkStreamChannel;
import com.waker.server.channel.dingtalk.DingTalkStreamTransport;
import com.waker.server.channel.feishu.FeishuStreamChannel;
import com.waker.server.channel.feishu.FeishuStreamTransport;
import com.waker.server.channel.policy.ChannelAgentBridge;
import com.waker.server.channel.policy.ChannelDedupeStore;
import com.waker.server.channel.policy.DwsDirectSender;
import com.waker.server.channel.policy.EmployeeMentionResolver;
import com.waker.server.channel.policy.ProactiveImDispatcher;
import com.waker.server.channel.policy.ProactiveSessionTracker;
import com.waker.server.channel.policy.WakerChannelAgentBridge;
import com.waker.server.channel.policy.WakerChannelRunPolicy;
import com.waker.server.channel.wechat.WechatApiClient;
import com.waker.server.channel.wechat.WechatQrLoginManager;
import com.waker.server.channel.wechat.WechatStreamChannel;
import com.waker.server.dws.DwsPersonalAssistantService;
import com.waker.server.model.ModelCatalogService;
import com.waker.storage.approval.ToolApprovalRepository;
import com.waker.storage.channel.ChannelConnectCodeRepository;
import com.waker.storage.channel.ChannelConnectionRepository;
import com.waker.storage.channel.ChannelRuntimeConfigRepository;
import com.waker.storage.channel.ChannelSecretCrypto;
import com.waker.storage.channel.ChannelThreadBindingRepository;
import com.waker.storage.channel.InMemoryChannelConnectCodeRepository;
import com.waker.storage.channel.InMemoryChannelConnectionRepository;
import com.waker.storage.channel.InMemoryChannelRuntimeConfigRepository;
import com.waker.storage.channel.InMemoryChannelThreadBindingRepository;
import com.waker.storage.channel.JdbcChannelConnectCodeRepository;
import com.waker.storage.channel.JdbcChannelConnectionRepository;
import com.waker.storage.channel.JdbcChannelRuntimeConfigRepository;
import com.waker.storage.channel.JdbcChannelThreadBindingRepository;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.thread.ThreadMetaRepository;
import io.agentscope.core.state.AgentStateStore;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Spring configuration assembling S10 IM channel storage repositories (JDBC when a {@link JdbcTemplate} is present,
 * thread-safe {@code InMemory*} fallback otherwise), message bus, DingTalk/WeChat Stream connectors, {@code @employee}
 * task routing, and proactive IM briefing dispatch without modifying shared core auto-configurations.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChannelsProperties.class)
public class ChannelsConfiguration {

    @Bean
    @ConditionalOnMissingBean(ChannelSecretCrypto.class)
    public ChannelSecretCrypto channelSecretCrypto(
            ChannelsProperties properties, ObjectProvider<AuthProperties> authPropertiesProvider) {
        String key = properties.secretEncryptionKey();
        if (key == null || key.isBlank()) {
            AuthProperties authProps = authPropertiesProvider.getIfAvailable();
            if (authProps != null
                    && authProps.jwtSecret() != null
                    && !authProps.jwtSecret().isBlank()) {
                key = "waker-channel-crypto:" + authProps.jwtSecret();
            }
        }
        return ChannelSecretCrypto.withKey(key);
    }

    @Bean
    @ConditionalOnMissingBean(ChannelThreadBindingRepository.class)
    public ChannelThreadBindingRepository channelThreadBindingRepository(
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcChannelThreadBindingRepository(jdbcTemplate)
                : new InMemoryChannelThreadBindingRepository();
    }

    @Bean
    @ConditionalOnMissingBean(ChannelConnectionRepository.class)
    public ChannelConnectionRepository channelConnectionRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcChannelConnectionRepository(jdbcTemplate)
                : new InMemoryChannelConnectionRepository();
    }

    @Bean
    @ConditionalOnMissingBean(ChannelConnectCodeRepository.class)
    public ChannelConnectCodeRepository channelConnectCodeRepository(
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcChannelConnectCodeRepository(jdbcTemplate)
                : new InMemoryChannelConnectCodeRepository();
    }

    @Bean
    @ConditionalOnMissingBean(ChannelRuntimeConfigRepository.class)
    public ChannelRuntimeConfigRepository channelRuntimeConfigRepository(
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider, ChannelSecretCrypto secretCrypto) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        return jdbcTemplate != null
                ? new JdbcChannelRuntimeConfigRepository(jdbcTemplate, secretCrypto)
                : new InMemoryChannelRuntimeConfigRepository(secretCrypto);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(ChannelMessageBus.class)
    public ChannelMessageBus channelMessageBus() {
        return new ChannelMessageBus();
    }

    @Bean
    @ConditionalOnMissingBean(ChannelDedupeStore.class)
    public ChannelDedupeStore channelDedupeStore() {
        return new ChannelDedupeStore();
    }

    @Bean
    @ConditionalOnMissingBean(ProactiveSessionTracker.class)
    public ProactiveSessionTracker proactiveSessionTracker() {
        return new ProactiveSessionTracker();
    }

    @Bean
    @ConditionalOnMissingBean(DingTalkStreamTransport.class)
    public DingTalkStreamTransport dingTalkStreamTransport() {
        return new DingTalkStreamTransport.SdkTransport();
    }

    @Bean
    @ConditionalOnMissingBean(FeishuStreamTransport.class)
    public FeishuStreamTransport feishuStreamTransport() {
        return new FeishuStreamTransport.SdkTransport();
    }

    @Bean
    @ConditionalOnMissingBean(WechatApiClient.class)
    public WechatApiClient wechatApiClient() {
        return new WechatApiClient.HttpWechatApiClient();
    }

    @Bean
    @ConditionalOnMissingBean(DingTalkStreamChannel.class)
    public DingTalkStreamChannel dingTalkStreamChannel(ChannelMessageBus bus, DingTalkStreamTransport transport) {
        return new DingTalkStreamChannel(bus, transport);
    }

    @Bean
    @ConditionalOnMissingBean(FeishuStreamChannel.class)
    public FeishuStreamChannel feishuStreamChannel(ChannelMessageBus bus, FeishuStreamTransport transport) {
        return new FeishuStreamChannel(bus, transport);
    }

    @Bean
    @ConditionalOnMissingBean(WechatStreamChannel.class)
    public WechatStreamChannel wechatStreamChannel(ChannelMessageBus bus, WechatApiClient apiClient) {
        return new WechatStreamChannel(bus, apiClient);
    }

    @Bean
    @ConditionalOnMissingBean(WechatQrLoginManager.class)
    public WechatQrLoginManager wechatQrLoginManager(WechatApiClient apiClient) {
        return new WechatQrLoginManager(apiClient);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(ChannelService.class)
    public ChannelService channelService(
            ChannelMessageBus bus,
            DingTalkStreamChannel dingTalkStreamChannel,
            FeishuStreamChannel feishuStreamChannel,
            WechatStreamChannel wechatStreamChannel) {
        ChannelService service = new ChannelService(bus);
        service.registerAdapter(dingTalkStreamChannel);
        service.registerAdapter(feishuStreamChannel);
        service.registerAdapter(wechatStreamChannel);
        return service;
    }

    @Bean
    @ConditionalOnMissingBean(ChannelAgentBridge.class)
    public WakerChannelAgentBridge wakerChannelAgentBridge(
            DigitalEmployeeRegistry employeeRegistry,
            DigitalEmployeeAgentFactory agentFactory,
            ObjectProvider<ThreadMetaRepository> threadMetaRepositoryProvider,
            ObjectProvider<ProactiveDigestRepository> digestRepositoryProvider,
            ObjectProvider<AgentStateStore> stateStoreProvider,
            ObjectProvider<ModelCatalogService> modelCatalogServiceProvider,
            ObjectProvider<HitlExecutionService> hitlExecutionServiceProvider,
            ObjectProvider<ToolApprovalRepository> approvalRepositoryProvider) {
        return new WakerChannelAgentBridge(
                employeeRegistry,
                agentFactory,
                threadMetaRepositoryProvider.getIfAvailable(),
                digestRepositoryProvider.getIfAvailable(),
                stateStoreProvider.getIfAvailable(),
                modelCatalogServiceProvider.getIfAvailable(),
                hitlExecutionServiceProvider.getIfAvailable(),
                approvalRepositoryProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(WakerChannelRunPolicy.class)
    public WakerChannelRunPolicy wakerChannelRunPolicy(
            ChannelMessageBus bus,
            ChannelConnectCodeRepository connectCodeRepository,
            ChannelConnectionRepository connectionRepository,
            ChannelThreadBindingRepository threadBindingRepository,
            ObjectProvider<ProactiveDigestRepository> digestRepositoryProvider,
            DigitalEmployeeRegistry employeeRegistry,
            ChannelAgentBridge agentBridge,
            ProactiveSessionTracker sessionTracker,
            ChannelDedupeStore dedupeStore,
            ChannelsProperties properties) {
        Set<String> mergedAliases = new LinkedHashSet<>(EmployeeMentionResolver.DEFAULT_BOT_ALIASES);
        if (properties.botAliases() != null) {
            for (String alias : properties.botAliases()) {
                if (alias != null && !alias.isBlank()) {
                    mergedAliases.add(alias.trim().toLowerCase());
                }
            }
        }
        return new WakerChannelRunPolicy(
                bus,
                connectCodeRepository,
                connectionRepository,
                threadBindingRepository,
                digestRepositoryProvider.getIfAvailable(),
                employeeRegistry,
                agentBridge,
                sessionTracker,
                dedupeStore,
                Set.copyOf(mergedAliases));
    }

    @Bean
    @ConditionalOnMissingBean(ProactiveImDispatcher.class)
    public ProactiveImDispatcher proactiveImDispatcher(
            NotificationOutboxRepository outboxRepository,
            ProactiveDigestRepository digestRepository,
            ChannelConnectionRepository connectionRepository,
            ChannelThreadBindingRepository threadBindingRepository,
            ObjectProvider<ThreadMetaRepository> threadMetaRepositoryProvider,
            ChannelService channelService,
            ProactiveSessionTracker sessionTracker,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<DwsPersonalAssistantService> dwsAssistantProvider) {
        DwsPersonalAssistantService dwsService = dwsAssistantProvider.getIfAvailable();
        DwsDirectSender dwsDirectSender = dwsService == null ? null : dwsService::sendDirectDmWithReceipt;
        return new ProactiveImDispatcher(
                outboxRepository,
                digestRepository,
                connectionRepository,
                threadBindingRepository,
                threadMetaRepositoryProvider.getIfAvailable(),
                channelService,
                sessionTracker,
                clockProvider.getIfAvailable(Clock::systemUTC),
                dwsDirectSender);
    }

    @Bean
    @ConditionalOnMissingBean(ChannelGatewayService.class)
    public ChannelGatewayService channelGatewayService(
            ChannelsProperties properties,
            ChannelService channelService,
            WechatQrLoginManager wechatQrLoginManager,
            ChannelConnectionRepository connectionRepository,
            ChannelConnectCodeRepository connectCodeRepository,
            ChannelRuntimeConfigRepository runtimeConfigRepository,
            ObjectProvider<ProactiveImDispatcher> proactiveImDispatcherProvider,
            ObjectProvider<ProactiveDigestRepository> proactiveDigestRepositoryProvider,
            ObjectProvider<ClusterLeaseCoordinator> leaseCoordinatorProvider,
            Environment environment) {
        boolean singleActive =
                environment.getProperty("waker.channels.cluster-single-active", Boolean.class, Boolean.FALSE);
        return new ChannelGatewayService(
                properties,
                channelService,
                wechatQrLoginManager,
                connectionRepository,
                connectCodeRepository,
                runtimeConfigRepository,
                proactiveImDispatcherProvider.getIfAvailable(),
                proactiveDigestRepositoryProvider.getIfAvailable(),
                leaseCoordinatorProvider.getIfAvailable(),
                singleActive);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "waker.channels", name = "proactive-dispatch-enabled", havingValue = "true")
    static class ProactiveImDispatchPollingConfiguration {

        @Bean
        ProactiveImDispatchPoller proactiveImDispatchPoller(
                ProactiveImDispatcher dispatcher,
                ObjectProvider<ClusterLeaseCoordinator> leaseCoordinatorProvider,
                ChannelsProperties properties) {
            Duration leaseTtl = Duration.ofMillis(Math.max(properties.pollIntervalMs() * 2L, 15_000L));
            return new ProactiveImDispatchPoller(
                    dispatcher, leaseCoordinatorProvider.getIfAvailable(LocalClusterLeaseCoordinator::new), leaseTtl);
        }
    }

    static final class ProactiveImDispatchPoller {

        private static final Logger log = LoggerFactory.getLogger(ProactiveImDispatchPoller.class);
        private static final String LEASE_OUTBOX_DISPATCH = "proactive:outbox-dispatch";

        private final ProactiveImDispatcher dispatcher;
        private final ClusterLeaseCoordinator leaseCoordinator;
        private final Duration leaseTtl;

        ProactiveImDispatchPoller(
                ProactiveImDispatcher dispatcher, ClusterLeaseCoordinator leaseCoordinator, Duration leaseTtl) {
            this.dispatcher = dispatcher;
            this.leaseCoordinator = leaseCoordinator != null ? leaseCoordinator : new LocalClusterLeaseCoordinator();
            this.leaseTtl = leaseTtl != null ? leaseTtl : Duration.ofSeconds(60);
        }

        @Scheduled(fixedDelayString = "${waker.channels.poll-interval-ms:30000}")
        void poll() {
            try (TraceContext.Scope ignored =
                    TraceContext.newTrace("system-im-dispatch").openScope()) {
                leaseCoordinator.runIfLeader(
                        LEASE_OUTBOX_DISPATCH, leaseTtl, () -> dispatcher.dispatchPendingOutbox(50));
            } catch (Exception ex) {
                log.error("Proactive IM outbox dispatch poller error", ex);
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "waker.channels", name = "cluster-single-active", havingValue = "true")
    static class ChannelSingleActiveLeaderConfiguration {

        @Bean
        ChannelSingleActiveCoordinator channelSingleActiveCoordinator(
                ChannelGatewayService gatewayService,
                ChannelService channelService,
                ObjectProvider<ClusterLeaseCoordinator> leaseCoordinatorProvider,
                ChannelsProperties properties) {
            Duration leaseTtl = Duration.ofMillis(Math.max(properties.pollIntervalMs() * 2L, 20_000L));
            return new ChannelSingleActiveCoordinator(
                    gatewayService,
                    channelService,
                    leaseCoordinatorProvider.getIfAvailable(LocalClusterLeaseCoordinator::new),
                    leaseTtl);
        }
    }

    /**
     * Optional multi-replica single-active coordinator for stateful IM stream channels
     * (DingTalk Stream, Feishu WebSocket, WeChat iLink). Ensures only the elected leader replica
     * holds live stream connections and automatically fails over when the leader lease expires.
     */
    static final class ChannelSingleActiveCoordinator {

        private static final Logger log = LoggerFactory.getLogger(ChannelSingleActiveCoordinator.class);
        static final String LEASE_STREAM_LEADER = "channels:stream-leader";

        private final ChannelGatewayService gatewayService;
        private final ChannelService channelService;
        private final ClusterLeaseCoordinator leaseCoordinator;
        private final Duration leaseTtl;
        private volatile boolean currentlyLeader;

        ChannelSingleActiveCoordinator(
                ChannelGatewayService gatewayService,
                ChannelService channelService,
                ClusterLeaseCoordinator leaseCoordinator,
                Duration leaseTtl) {
            this.gatewayService = gatewayService;
            this.channelService = channelService;
            this.leaseCoordinator = leaseCoordinator != null ? leaseCoordinator : new LocalClusterLeaseCoordinator();
            this.leaseTtl = leaseTtl != null ? leaseTtl : Duration.ofSeconds(60);
        }

        @Scheduled(initialDelayString = "1000", fixedDelayString = "${waker.channels.leader-heartbeat-ms:10000}")
        void reconcileLeadership() {
            boolean elected = leaseCoordinator.tryAcquireOrRenewLease(LEASE_STREAM_LEADER, leaseTtl);
            if (elected) {
                if (!currentlyLeader || !channelService.hasAnyRunningAdapter()) {
                    currentlyLeader = true;
                    log.info("Acquired IM stream leader lease on node={}", leaseCoordinator.nodeId());
                    gatewayService.startConfiguredChannels();
                }
            } else if (currentlyLeader || channelService.hasAnyRunningAdapter()) {
                currentlyLeader = false;
                log.info("Stepping down from IM stream leadership on node={}", leaseCoordinator.nodeId());
                channelService.pauseAllAdapters();
            }
        }
    }
}
