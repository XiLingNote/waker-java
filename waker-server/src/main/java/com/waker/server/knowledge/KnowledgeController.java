package com.waker.server.knowledge;

import com.waker.knowledge.config.WakerKnowledgeProperties;
import com.waker.knowledge.rag.CompositeKnowledgeGateway;
import com.waker.knowledge.rag.KnowledgeContracts;
import com.waker.knowledge.rag.KnowledgeProvider;
import com.waker.knowledge.rag.KnowledgeSourceFormatter;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes the authenticated user's available knowledge catalog ({@code GET /api/knowledge/catalog}),
 * combining personal project document libraries with enabled external knowledge providers (RAGFlow / LightRAG).
 */
@RestController
@RequestMapping("/api/knowledge")
public final class KnowledgeController {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeController.class);
    private static final int MAX_DOCS_PER_PROJECT = 50;
    private static final int DEFAULT_CATALOG_PAGE_SIZE = 50;

    private final ProjectRepository projectRepository;
    private final ProjectDocumentRepository projectDocumentRepository;
    private final CompositeKnowledgeGateway knowledgeGateway;
    private final WakerKnowledgeProperties knowledgeProperties;

    public KnowledgeController(
            ObjectProvider<ProjectRepository> projectRepositoryProvider,
            ObjectProvider<ProjectDocumentRepository> projectDocumentRepositoryProvider,
            ObjectProvider<CompositeKnowledgeGateway> knowledgeGatewayProvider,
            ObjectProvider<WakerKnowledgeProperties> knowledgePropertiesProvider) {
        this.projectRepository = projectRepositoryProvider == null ? null : projectRepositoryProvider.getIfAvailable();
        this.projectDocumentRepository =
                projectDocumentRepositoryProvider == null ? null : projectDocumentRepositoryProvider.getIfAvailable();
        this.knowledgeGateway = knowledgeGatewayProvider == null ? null : knowledgeGatewayProvider.getIfAvailable();
        this.knowledgeProperties =
                knowledgePropertiesProvider == null ? null : knowledgePropertiesProvider.getIfAvailable();
    }

    @GetMapping("/catalog")
    public Map<String, Object> catalog(@RequestParam(value = "q", required = false) String query) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String userId = user.userId();
        String search = query == null ? "" : query.trim();

        List<Map<String, Object>> projectEntries = new ArrayList<>();
        int totalDocuments = 0;
        if (projectRepository != null) {
            List<ProjectRecord> userProjects = projectRepository.listByUser(userId, Boolean.FALSE);
            for (ProjectRecord project : userProjects) {
                List<ProjectDocumentRecord> docs = projectDocumentRepository == null
                        ? List.of()
                        : projectDocumentRepository.listActiveByProject(project.id(), userId, MAX_DOCS_PER_PROJECT, 0);
                int docCount = projectDocumentRepository == null
                        ? docs.size()
                        : projectDocumentRepository.countActiveByProject(project.id(), userId);

                List<Map<String, Object>> docItems = new ArrayList<>();
                for (ProjectDocumentRecord doc : docs) {
                    if (!matchesQuery(search, doc.name(), doc.summary(), project.name())) {
                        continue;
                    }
                    Map<String, Object> docMap = new LinkedHashMap<>();
                    docMap.put("id", doc.id());
                    docMap.put("project_id", doc.projectId());
                    docMap.put("name", doc.name());
                    docMap.put("size_bytes", doc.sizeBytes());
                    docMap.put("mime_type", doc.mimeType());
                    docMap.put("summary", doc.summary());
                    docMap.put(
                            "updated_at",
                            doc.updatedAt() != null ? doc.updatedAt().toString() : null);
                    docItems.add(docMap);
                }

                if (!search.isEmpty()
                        && docItems.isEmpty()
                        && !matchesQuery(search, project.name(), project.description())) {
                    continue;
                }

                totalDocuments += docCount;
                Map<String, Object> projMap = new LinkedHashMap<>();
                projMap.put("id", project.id());
                projMap.put("name", project.name());
                projMap.put("description", project.description());
                projMap.put("document_count", docCount);
                projMap.put("documents", docItems);
                projMap.put(
                        "updated_at",
                        project.updatedAt() != null ? project.updatedAt().toString() : null);
                projectEntries.add(projMap);
            }
        }

        List<Map<String, Object>> providerEntries = new ArrayList<>();
        List<Map<String, Object>> externalDatasets = new ArrayList<>();
        List<String> enabledExternalProviders = new ArrayList<>();
        Set<String> seenDatasetIds = new LinkedHashSet<>();

        List<KnowledgeProvider> registered =
                knowledgeGateway == null ? List.of() : knowledgeGateway.registeredProviders();
        for (KnowledgeProvider provider : registered) {
            if (provider == null) {
                continue;
            }
            boolean enabled = provider.isEnabled();
            String typeKey = provider.providerType() == null
                    ? "custom"
                    : provider.providerType().layerKey();
            List<String> caps =
                    provider.capabilities().operations().stream().sorted().toList();

            Map<String, Object> provMap = new LinkedHashMap<>();
            provMap.put("name", provider.providerName());
            provMap.put("type", typeKey);
            provMap.put("enabled", enabled);
            provMap.put("capabilities", caps);

            List<Map<String, Object>> providerDatasets = new ArrayList<>();
            boolean available = enabled;
            String degradedError = null;

            if (enabled && provider.providerType() != KnowledgeContracts.ProviderType.PROJECT_DOCUMENT) {
                enabledExternalProviders.add(provider.providerName());
                if (provider instanceof KnowledgeProvider.CatalogKnowledgeProvider catalogProvider) {
                    try {
                        KnowledgeContracts.RetrievalCatalogPage page = catalogProvider.listCorpora(
                                KnowledgeContracts.KnowledgeScope.ofUser(userId), 1, DEFAULT_CATALOG_PAGE_SIZE, search);
                        if (page != null && page.items() != null) {
                            for (KnowledgeContracts.RetrievalCatalogItem item : page.items()) {
                                if (item == null
                                        || item.id() == null
                                        || item.id().isBlank()) {
                                    continue;
                                }
                                Map<String, Object> ds = toDatasetMap(
                                        item.id(),
                                        item.name(),
                                        item.description(),
                                        provider.providerName(),
                                        typeKey,
                                        item.documentCount(),
                                        item.updatedAt());
                                providerDatasets.add(ds);
                                if (seenDatasetIds.add(item.id())) {
                                    externalDatasets.add(ds);
                                }
                            }
                        }
                    } catch (Exception ex) {
                        available = false;
                        degradedError = sanitizeError(ex);
                        log.warn(
                                "Knowledge catalog query degraded for provider '{}': {}",
                                provider.providerName(),
                                degradedError);
                    }
                }
                if (providerDatasets.isEmpty()
                        && provider.providerType() == KnowledgeContracts.ProviderType.RAGFLOW
                        && knowledgeProperties != null) {
                    for (String defaultDsId : knowledgeProperties.ragflow().defaultDatasetIds()) {
                        if (defaultDsId == null || defaultDsId.isBlank()) {
                            continue;
                        }
                        if (!search.isEmpty() && !matchesQuery(search, defaultDsId)) {
                            continue;
                        }
                        Map<String, Object> ds = toDatasetMap(
                                defaultDsId,
                                defaultDsId,
                                "Configured default RAGFlow dataset",
                                provider.providerName(),
                                typeKey,
                                null,
                                null);
                        providerDatasets.add(ds);
                        if (seenDatasetIds.add(defaultDsId)) {
                            externalDatasets.add(ds);
                        }
                    }
                }
            }

            provMap.put("available", available);
            if (degradedError != null) {
                provMap.put("error", degradedError);
            }
            provMap.put("datasets", providerDatasets);
            providerEntries.add(provMap);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projects", projectEntries);
        body.put("providers", providerEntries);
        body.put("datasets", externalDatasets);
        body.put("total_projects", projectEntries.size());
        body.put("total_documents", totalDocuments);
        body.put("total_datasets", externalDatasets.size());
        body.put("enabled_external_providers", enabledExternalProviders);
        return body;
    }

    private static Map<String, Object> toDatasetMap(
            String id,
            String name,
            String description,
            String providerName,
            String providerType,
            Integer documentCount,
            String updatedAt) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("name", (name == null || name.isBlank()) ? id : name);
        map.put("description", description == null ? "" : description);
        map.put("provider", providerName);
        map.put("provider_type", providerType);
        map.put("document_count", documentCount);
        map.put("updated_at", updatedAt);
        return map;
    }

    private static boolean matchesQuery(String query, String... fields) {
        if (query == null || query.isBlank()) {
            return true;
        }
        String needle = query.toLowerCase(java.util.Locale.ROOT);
        for (String field : fields) {
            if (field != null && field.toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private String sanitizeError(Exception ex) {
        List<String> secrets = new ArrayList<>();
        if (knowledgeProperties != null) {
            if (!knowledgeProperties.ragflow().apiKey().isBlank()) {
                secrets.add(knowledgeProperties.ragflow().apiKey());
            }
            if (!knowledgeProperties.lightrag().apiKey().isBlank()) {
                secrets.add(knowledgeProperties.lightrag().apiKey());
            }
        }
        String raw = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        return KnowledgeSourceFormatter.truncateSafe(KnowledgeSourceFormatter.sanitizeText(raw, secrets), 200, "...");
    }
}
