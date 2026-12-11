package com.waker.knowledge.tool;

import com.waker.knowledge.memory.DeerMemService;
import com.waker.knowledge.rag.CompositeKnowledgeGateway;
import com.waker.knowledge.rag.KnowledgeContracts;
import io.agentscope.core.tool.Toolkit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.springframework.lang.Nullable;

/**
 * Layer 5 factory for creating scoped {@link WakerKnowledgeTools} adapters and registering them
 * into AgentScope {@link Toolkit} instances for {@code waker-runtime}.
 */
public final class KnowledgeToolFactory {

    private final CompositeKnowledgeGateway knowledgeGateway;
    private final DeerMemService deerMemService;

    public KnowledgeToolFactory(CompositeKnowledgeGateway knowledgeGateway, DeerMemService deerMemService) {
        this.knowledgeGateway = Objects.requireNonNull(knowledgeGateway, "knowledgeGateway must not be null");
        this.deerMemService = Objects.requireNonNull(deerMemService, "deerMemService must not be null");
    }

    public WakerKnowledgeTools createUnboundTools() {
        return new WakerKnowledgeTools(knowledgeGateway, deerMemService);
    }

    public WakerKnowledgeTools createBoundTools(
            String userId,
            @Nullable String agentName,
            @Nullable String projectId,
            @Nullable List<String> allowedCorpusIds,
            @Nullable Set<String> layerFilter,
            @Nullable Consumer<List<KnowledgeContracts.KnowledgeSource>> sourceArtifactSink) {
        return new WakerKnowledgeTools(
                knowledgeGateway,
                deerMemService,
                userId,
                agentName,
                projectId,
                allowedCorpusIds,
                layerFilter,
                sourceArtifactSink);
    }

    public void registerInto(Toolkit toolkit) {
        Objects.requireNonNull(toolkit, "toolkit must not be null");
        toolkit.registerTool(createUnboundTools());
    }

    public void registerBoundToolsInto(
            Toolkit toolkit,
            String userId,
            @Nullable String agentName,
            @Nullable String projectId,
            @Nullable KnowledgeContracts.KnowledgeScope scope,
            @Nullable Consumer<List<KnowledgeContracts.KnowledgeSource>> sourceArtifactSink) {
        Objects.requireNonNull(toolkit, "toolkit must not be null");
        List<String> corpora = scope == null ? null : scope.allowedCorpusIds();
        Set<String> layers = scope == null ? null : scope.layerFilter();
        WakerKnowledgeTools tools = createBoundTools(userId, agentName, projectId, corpora, layers, sourceArtifactSink);
        Toolkit staging = new Toolkit();
        staging.registerTool(tools);
        for (String toolName : staging.getToolNames()) {
            if (scope != null && scope.isDisabled() && "knowledge_search".equals(toolName)) {
                continue;
            }
            toolkit.registerAgentTool(staging.getTool(toolName));
        }
    }
}
