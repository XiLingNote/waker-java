package com.waker.knowledge.rag;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.knowledge.support.TextSearchTokenizer;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.lang.Nullable;

/**
 * Layer 2: Local project document retrieval provider backed by {@link ProjectDocumentRepository}.
 * Strictly enforces {@code projectId} + {@code userId} ownership and excludes trashed documents.
 */
public final class ProjectDocumentKnowledgeProvider implements KnowledgeProvider {

    private static final int MAX_SCAN_LIMIT = 500;

    @Nullable
    private final ProjectDocumentRepository projectDocumentRepository;

    @Nullable
    private final ProjectRepository projectRepository;

    public ProjectDocumentKnowledgeProvider(@Nullable ProjectDocumentRepository projectDocumentRepository) {
        this(projectDocumentRepository, null);
    }

    public ProjectDocumentKnowledgeProvider(
            @Nullable ProjectDocumentRepository projectDocumentRepository,
            @Nullable ProjectRepository projectRepository) {
        this.projectDocumentRepository = projectDocumentRepository;
        this.projectRepository = projectRepository;
    }

    @Override
    public String providerName() {
        return "project_document";
    }

    @Override
    public KnowledgeContracts.ProviderType providerType() {
        return KnowledgeContracts.ProviderType.PROJECT_DOCUMENT;
    }

    @Override
    public boolean isEnabled() {
        return projectDocumentRepository != null;
    }

    @Override
    public List<KnowledgeContracts.RetrievalHit> retrieve(KnowledgeContracts.KnowledgeQuery query) {
        Objects.requireNonNull(query, "query must not be null");
        if (projectDocumentRepository == null) {
            return List.of();
        }
        KnowledgeContracts.KnowledgeScope scope = query.scope();
        if (scope == null || scope.isDisabled()) {
            return List.of();
        }
        String userId = scope.userId();
        if (userId == null || userId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "scope.userId must not be blank");
        }
        List<String> queryTerms = TextSearchTokenizer.tokenize(query.query());
        String normalizedQuery = query.query().trim().toLowerCase(Locale.ROOT);
        List<ScoredDocument> scored = new ArrayList<>();

        List<String> targetProjectIds = resolveTargetProjectIds(query, scope, userId);
        if (!targetProjectIds.isEmpty()) {
            for (String projectId : targetProjectIds) {
                if (projectRepository != null) {
                    ProjectRecord project = projectRepository
                            .findById(projectId)
                            .orElseThrow(
                                    () -> new WakerException(ErrorCode.NOT_FOUND, "Project not found: " + projectId));
                    if (!Objects.equals(userId, project.userId())) {
                        throw new WakerException(
                                ErrorCode.FORBIDDEN, "Cross-project document access denied for projectId=" + projectId);
                    }
                }

                List<ProjectDocumentRecord> docs =
                        projectDocumentRepository.listActiveByProject(projectId, userId, MAX_SCAN_LIMIT, 0);
                if (docs == null || docs.isEmpty()) {
                    continue;
                }

                Set<String> allowedDocIds = resolveAllowedDocumentIds(scope, projectId);
                for (ProjectDocumentRecord doc : docs) {
                    if (doc == null
                            || doc.isTrashed()
                            || !Objects.equals(userId, doc.userId())
                            || !Objects.equals(projectId, doc.projectId())) {
                        continue;
                    }
                    if (!allowedDocIds.isEmpty() && !allowedDocIds.contains(doc.id())) {
                        continue;
                    }
                    double score = computeRelevance(doc, normalizedQuery, queryTerms);
                    if (score > 0.0) {
                        scored.add(new ScoredDocument(doc, score));
                    }
                }
            }
        } else if (isUnscopedAllMode(query, scope)) {
            List<ProjectDocumentRecord> allUserDocs =
                    projectDocumentRepository.listActiveByUser(userId, MAX_SCAN_LIMIT, 0);
            if (allUserDocs != null) {
                for (ProjectDocumentRecord doc : allUserDocs) {
                    if (doc == null || doc.isTrashed() || !Objects.equals(userId, doc.userId())) {
                        continue;
                    }
                    String docProjectId = doc.projectId();
                    Set<String> allowedDocIds =
                            docProjectId == null ? Set.of() : resolveAllowedDocumentIds(scope, docProjectId);
                    if (!allowedDocIds.isEmpty() && !allowedDocIds.contains(doc.id())) {
                        continue;
                    }
                    double score = computeRelevance(doc, normalizedQuery, queryTerms);
                    if (score > 0.0) {
                        scored.add(new ScoredDocument(doc, score));
                    }
                }
            }
        }

        if (scored.isEmpty()) {
            return List.of();
        }

        scored.sort(Comparator.comparingDouble(ScoredDocument::score)
                .reversed()
                .thenComparing(
                        s -> s.doc().updatedAt() != null ? s.doc().updatedAt() : Instant.EPOCH,
                        Comparator.reverseOrder()));

        int limit = Math.max(1, query.topK());
        List<KnowledgeContracts.RetrievalHit> hits = new ArrayList<>();
        for (int i = 0; i < scored.size() && i < limit; i++) {
            ScoredDocument entry = scored.get(i);
            ProjectDocumentRecord doc = entry.doc();
            String docProjectId = doc.projectId();
            String content = formatDocumentContent(doc);
            String title = doc.name() == null || doc.name().isBlank() ? "Untitled Document" : doc.name();
            String sourceUri = "project://" + docProjectId + "/documents/" + doc.id();

            hits.add(new KnowledgeContracts.RetrievalHit(
                    "project_doc:" + doc.id(),
                    KnowledgeContracts.ProviderType.PROJECT_DOCUMENT,
                    providerName(),
                    docProjectId,
                    doc.id(),
                    title,
                    sourceUri,
                    content,
                    Math.min(1.0, entry.score()),
                    Map.of(
                            "user_id", userId,
                            "project_id", docProjectId,
                            "mime_type", doc.mimeType() == null ? "application/octet-stream" : doc.mimeType())));
        }
        return List.copyOf(hits);
    }

    private List<String> resolveTargetProjectIds(
            KnowledgeContracts.KnowledgeQuery query, KnowledgeContracts.KnowledgeScope scope, String userId) {
        if (scope.projectId() != null && !scope.projectId().isBlank()) {
            return List.of(scope.projectId().trim());
        }
        Object rawSelected = query.metadata().get("selected_project_ids");
        if (rawSelected instanceof List<?> list && !list.isEmpty()) {
            Set<String> ids = new LinkedHashSet<>();
            for (Object item : list) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) {
                        ids.add(s);
                    }
                }
            }
            return List.copyOf(ids);
        }
        if (isUnscopedAllMode(query, scope) && projectRepository != null) {
            List<ProjectRecord> userProjects = projectRepository.listByUser(userId, false);
            if (userProjects != null && !userProjects.isEmpty()) {
                Set<String> ids = new LinkedHashSet<>();
                for (ProjectRecord project : userProjects) {
                    if (project != null
                            && !project.archived()
                            && Objects.equals(userId, project.userId())
                            && project.id() != null
                            && !project.id().isBlank()) {
                        ids.add(project.id().trim());
                    }
                }
                return List.copyOf(ids);
            }
        }
        return List.of();
    }

    private static boolean isUnscopedAllMode(
            KnowledgeContracts.KnowledgeQuery query, KnowledgeContracts.KnowledgeScope scope) {
        if (scope.mode() != KnowledgeContracts.ScopeMode.ALL) {
            return false;
        }
        if (scope.projectId() != null && !scope.projectId().isBlank()) {
            return false;
        }
        return !query.metadata().containsKey("selected_project_ids");
    }

    private static Set<String> resolveAllowedDocumentIds(KnowledgeContracts.KnowledgeScope scope, String projectId) {
        Set<String> ids = new LinkedHashSet<>();
        List<String> byProject = scope.documentFiltersByCorpus().get(projectId);
        if (byProject != null) {
            ids.addAll(byProject);
        }
        List<String> byLayer = scope.documentFiltersByCorpus().get("project_document");
        if (byLayer != null) {
            ids.addAll(byLayer);
        }
        return Set.copyOf(ids);
    }

    private static double computeRelevance(ProjectDocumentRecord doc, String normalizedQuery, List<String> queryTerms) {
        String name = safeLower(doc.name());
        String summary = safeLower(doc.summary());
        String sourceName = safeLower(doc.sourceName());

        if (normalizedQuery.isEmpty()) {
            return 0.0;
        }
        double score = 0.0;
        if (name.contains(normalizedQuery)) {
            score += 0.55;
        }
        if (summary.contains(normalizedQuery)) {
            score += 0.45;
        }
        if (sourceName.contains(normalizedQuery)) {
            score += 0.25;
        }

        if (!queryTerms.isEmpty()) {
            int nameMatches = 0;
            int summaryMatches = 0;
            for (String term : queryTerms) {
                if (name.contains(term) || sourceName.contains(term)) {
                    nameMatches++;
                }
                if (summary.contains(term)) {
                    summaryMatches++;
                }
            }
            double total = queryTerms.size();
            score += 0.35 * (nameMatches / total);
            score += 0.30 * (summaryMatches / total);
        }
        return Math.min(1.0, score);
    }

    private static String formatDocumentContent(ProjectDocumentRecord doc) {
        StringBuilder sb = new StringBuilder();
        sb.append("Document: ").append(doc.name());
        if (doc.sourceName() != null && !doc.sourceName().isBlank()) {
            sb.append(" (source: ").append(doc.sourceName()).append(')');
        }
        if (doc.summary() != null && !doc.summary().isBlank()) {
            sb.append('\n').append(doc.summary().trim());
        }
        return sb.toString();
    }

    private static String safeLower(@Nullable String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private record ScoredDocument(ProjectDocumentRecord doc, double score) {}
}
