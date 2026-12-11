package com.waker.knowledge.rag;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Layer 2/3 SPI for pluggable enterprise knowledge retrieval providers.
 */
public interface KnowledgeProvider {

    String providerName();

    KnowledgeContracts.ProviderType providerType();

    default boolean isEnabled() {
        return true;
    }

    default KnowledgeContracts.KnowledgeCapabilities capabilities() {
        return resolveCapabilities(this);
    }

    List<KnowledgeContracts.RetrievalHit> retrieve(KnowledgeContracts.KnowledgeQuery query);

    /**
     * Optional capability for browsing available datasets/corpora.
     */
    interface CatalogKnowledgeProvider extends KnowledgeProvider {
        KnowledgeContracts.RetrievalCatalogPage listCorpora(
                KnowledgeContracts.KnowledgeScope scope, int page, int pageSize, String search);
    }

    /**
     * Optional capability for browsing documents inside a dataset/corpus.
     */
    interface DocumentCatalogProvider extends KnowledgeProvider {
        KnowledgeContracts.RetrievalCatalogPage listDocuments(
                String corpusId, KnowledgeContracts.KnowledgeScope scope, int page, int pageSize, String search);
    }

    /**
     * Optional capability for searching local knowledge graph entities/entries.
     */
    interface GraphEntriesKnowledgeProvider extends KnowledgeProvider {
        List<KnowledgeContracts.RetrievalHit> searchEntries(KnowledgeContracts.KnowledgeQuery query);
    }

    /**
     * Optional capability for searching knowledge graph entity relations.
     */
    interface EntityRelationsKnowledgeProvider extends KnowledgeProvider {
        List<KnowledgeContracts.RetrievalHit> searchRelations(KnowledgeContracts.KnowledgeQuery query);
    }

    static KnowledgeContracts.KnowledgeCapabilities resolveCapabilities(KnowledgeProvider provider) {
        if (provider == null) {
            return new KnowledgeContracts.KnowledgeCapabilities(Set.of());
        }
        Set<String> ops = new LinkedHashSet<>();
        ops.add("retrieve");
        ops.add("scoped_retrieve");
        if (provider instanceof CatalogKnowledgeProvider) {
            ops.add("catalog");
        }
        if (provider instanceof DocumentCatalogProvider) {
            ops.add("documents");
        }
        if (provider instanceof GraphEntriesKnowledgeProvider) {
            ops.add("entries");
        }
        if (provider instanceof EntityRelationsKnowledgeProvider) {
            ops.add("relations");
        }
        return new KnowledgeContracts.KnowledgeCapabilities(ops);
    }
}
