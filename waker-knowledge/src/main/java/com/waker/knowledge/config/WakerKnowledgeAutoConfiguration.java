package com.waker.knowledge.config;

import com.waker.knowledge.KnowledgeGateway;
import com.waker.knowledge.memory.DeerMemService;
import com.waker.knowledge.memory.InMemoryMemoryRepository;
import com.waker.knowledge.memory.MemoryExtractor;
import com.waker.knowledge.rag.CompositeKnowledgeGateway;
import com.waker.knowledge.rag.KnowledgeHttpTransport;
import com.waker.knowledge.rag.KnowledgeProvider;
import com.waker.knowledge.rag.KnowledgeScopeValidator;
import com.waker.knowledge.rag.KnowledgeSourceFormatter;
import com.waker.knowledge.rag.LightRagProvider;
import com.waker.knowledge.rag.ProjectDocumentKnowledgeProvider;
import com.waker.knowledge.rag.RagFlowProvider;
import com.waker.knowledge.tool.KnowledgeToolFactory;
import com.waker.knowledge.tool.WakerKnowledgeTools;
import com.waker.storage.config.WakerStorageAutoConfiguration;
import com.waker.storage.memory.MemoryRepository;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Spring Boot auto-configuration for Waker's 5-layer enterprise knowledge base and DeerMem long-term memory.
 * Provides safe in-memory fallback repositories when PostgreSQL is unavailable.
 */
@AutoConfiguration(after = WakerStorageAutoConfiguration.class)
@EnableConfigurationProperties(WakerKnowledgeProperties.class)
@ConditionalOnProperty(prefix = "waker.knowledge", name = "enabled", havingValue = "true", matchIfMissing = true)
public class WakerKnowledgeAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(MemoryRepository.class)
    public MemoryRepository inMemoryMemoryRepository() {
        return new InMemoryMemoryRepository();
    }

    @Bean
    @ConditionalOnMissingBean(KnowledgeHttpTransport.class)
    public KnowledgeHttpTransport knowledgeHttpTransport() {
        return new KnowledgeHttpTransport.JdkHttpKnowledgeTransport();
    }

    @Bean
    @ConditionalOnMissingBean(KnowledgeScopeValidator.class)
    public KnowledgeScopeValidator knowledgeScopeValidator(
            ObjectProvider<ProjectRepository> projectRepositoryProvider, WakerKnowledgeProperties properties) {
        WakerKnowledgeProperties.ScopeProperties scopeProps = properties.scope();
        return new KnowledgeScopeValidator(
                projectRepositoryProvider.getIfAvailable(),
                scopeProps.allowedCorpusIds(),
                scopeProps.strictCorpusAllowlist(),
                scopeProps.maxQueryLength(),
                scopeProps.maxTopK());
    }

    @Bean
    @ConditionalOnMissingBean(KnowledgeSourceFormatter.class)
    public KnowledgeSourceFormatter knowledgeSourceFormatter(WakerKnowledgeProperties properties) {
        WakerKnowledgeProperties.SourceProperties sourceProps = properties.source();
        List<String> secrets = new ArrayList<>();
        if (!properties.ragflow().apiKey().isBlank()) {
            secrets.add(properties.ragflow().apiKey());
        }
        if (!properties.lightrag().apiKey().isBlank()) {
            secrets.add(properties.lightrag().apiKey());
        }
        return new KnowledgeSourceFormatter(
                sourceProps.maxCharsPerHit(), sourceProps.maxTotalChars(), sourceProps.maxSnippetChars(), secrets);
    }

    @Bean
    @ConditionalOnMissingBean(RagFlowProvider.class)
    public RagFlowProvider ragFlowProvider(WakerKnowledgeProperties properties, KnowledgeHttpTransport httpTransport) {
        WakerKnowledgeProperties.RagFlowProperties ragflow = properties.ragflow();
        return new RagFlowProvider(
                ragflow.enabled(),
                ragflow.baseUrl(),
                ragflow.apiKey(),
                ragflow.defaultDatasetIds(),
                ragflow.timeoutMillis(),
                httpTransport);
    }

    @Bean
    @ConditionalOnMissingBean(LightRagProvider.class)
    public LightRagProvider lightRagProvider(
            WakerKnowledgeProperties properties, KnowledgeHttpTransport httpTransport) {
        WakerKnowledgeProperties.LightRagProperties lightrag = properties.lightrag();
        return new LightRagProvider(
                lightrag.enabled(),
                lightrag.baseUrl(),
                lightrag.apiKey(),
                lightrag.defaultMode(),
                lightrag.isOnlyNeedContext(),
                lightrag.timeoutMillis(),
                httpTransport);
    }

    @Bean
    @ConditionalOnMissingBean(ProjectDocumentKnowledgeProvider.class)
    public ProjectDocumentKnowledgeProvider projectDocumentKnowledgeProvider(
            ObjectProvider<ProjectDocumentRepository> documentRepositoryProvider,
            ObjectProvider<ProjectRepository> projectRepositoryProvider) {
        return new ProjectDocumentKnowledgeProvider(
                documentRepositoryProvider.getIfAvailable(), projectRepositoryProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(KnowledgeGateway.class)
    public CompositeKnowledgeGateway compositeKnowledgeGateway(
            KnowledgeScopeValidator scopeValidator,
            ObjectProvider<KnowledgeProvider> providersProvider,
            KnowledgeSourceFormatter sourceFormatter,
            WakerKnowledgeProperties properties) {
        List<KnowledgeProvider> providers = providersProvider.orderedStream().toList();
        return new CompositeKnowledgeGateway(
                scopeValidator,
                providers,
                sourceFormatter,
                properties.aggregateTimeoutMillis(),
                properties.failFastOnProviderError());
    }

    @Bean
    @ConditionalOnMissingBean(MemoryExtractor.class)
    public MemoryExtractor memoryExtractor(
            ObjectProvider<MemoryExtractor.FactExtractionModel> modelProvider, WakerKnowledgeProperties properties) {
        WakerKnowledgeProperties.MemoryProperties memProps = properties.memory();
        return new MemoryExtractor(
                modelProvider.getIfAvailable(), memProps.defaultHalfLifeDays(), memProps.maxMessageChars());
    }

    @Bean
    @ConditionalOnMissingBean(DeerMemService.class)
    public DeerMemService deerMemService(
            MemoryRepository memoryRepository,
            ObjectProvider<ProjectRepository> projectRepositoryProvider,
            MemoryExtractor memoryExtractor,
            ObjectProvider<Clock> clockProvider,
            WakerKnowledgeProperties properties) {
        WakerKnowledgeProperties.MemoryProperties memProps = properties.memory();
        return new DeerMemService(
                memoryRepository,
                projectRepositoryProvider.getIfAvailable(),
                memoryExtractor,
                memProps.maxFactsPerScope(),
                memProps.defaultHalfLifeDays(),
                memProps.promotionMinAccessCount(),
                memProps.promotionMinConfidence(),
                memProps.correctionBoostDelta(),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnBean(CompositeKnowledgeGateway.class)
    @ConditionalOnMissingBean(WakerKnowledgeTools.class)
    public WakerKnowledgeTools wakerKnowledgeTools(
            CompositeKnowledgeGateway knowledgeGateway, DeerMemService deerMemService) {
        return new WakerKnowledgeTools(knowledgeGateway, deerMemService);
    }

    @Bean
    @ConditionalOnBean(CompositeKnowledgeGateway.class)
    @ConditionalOnMissingBean(KnowledgeToolFactory.class)
    public KnowledgeToolFactory knowledgeToolFactory(
            CompositeKnowledgeGateway knowledgeGateway, DeerMemService deerMemService) {
        return new KnowledgeToolFactory(knowledgeGateway, deerMemService);
    }
}
