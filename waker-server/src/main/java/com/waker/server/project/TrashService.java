package com.waker.server.project;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.workspace.WorkspaceFileStore;
import com.waker.server.workspace.WorkspaceStorageProperties;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRecord;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Recoverable trash service for project shelf documents: lazy retention sweep, restore (with SHA-256 merge), and purge.
 */
@Service
public final class TrashService {

    private static final Logger log = LoggerFactory.getLogger(TrashService.class);

    private final ProjectDocumentRepository documentRepository;
    private final ProjectService projectService;
    private final ProjectDocumentService documentService;
    private final WorkspaceFileStore fileStore;
    private final WorkspaceStorageProperties properties;

    public TrashService(
            ProjectDocumentRepository documentRepository,
            ProjectService projectService,
            ProjectDocumentService documentService,
            WorkspaceFileStore fileStore,
            WorkspaceStorageProperties properties) {
        this.documentRepository = Objects.requireNonNull(documentRepository, "documentRepository must not be null");
        this.projectService = Objects.requireNonNull(projectService, "projectService must not be null");
        this.documentService = Objects.requireNonNull(documentService, "documentService must not be null");
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
        this.properties = properties == null ? WorkspaceStorageProperties.defaults() : properties;
    }

    public TrashListPage listTrashed(String userId, int limit, int offset) {
        sweepExpiredBestEffort(userId);
        List<ProjectDocumentRecord> rows = documentRepository.listTrashedByUser(userId, limit, offset);
        int total = documentRepository.countTrashedByUser(userId);
        return new TrashListPage(rows, total, limit, offset);
    }

    public RestoreResult restore(String documentId, String userId, String requestedProjectId) {
        ProjectDocumentRecord trashed = documentRepository
                .findTrashedByIdAndUser(documentId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Trash document not found"));

        String targetProjectId = (requestedProjectId != null && !requestedProjectId.isBlank())
                ? requestedProjectId.trim()
                : trashed.trashOriginProjectId();
        if (targetProjectId == null || targetProjectId.isBlank()) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Target project not found");
        }
        ProjectRecord targetProject = projectService.requireOwnedActive(targetProjectId, userId);

        Optional<ProjectDocumentRecord> duplicate =
                documentRepository.findActiveByProjectAndSha256(targetProject.id(), userId, trashed.sha256());
        if (duplicate.isPresent()) {
            purgeRowAndUnreferencedFiles(trashed, userId);
            return new RestoreResult(
                    "merged",
                    new ProjectDocumentService.DocumentView(
                            duplicate.get(), documentService.isContentMissing(duplicate.get())));
        }

        documentRepository.restoreFromTrash(documentId, userId, targetProject.id());
        ProjectDocumentRecord restored = documentRepository
                .findActiveByIdAndProject(documentId, targetProject.id(), userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Restored document not found"));
        return new RestoreResult(
                "restored",
                new ProjectDocumentService.DocumentView(restored, documentService.isContentMissing(restored)));
    }

    public void purgeOne(String documentId, String userId) {
        ProjectDocumentRecord trashed = documentRepository
                .findTrashedByIdAndUser(documentId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Trash document not found"));
        purgeRowAndUnreferencedFiles(trashed, userId);
    }

    public int purgeAll(String userId) {
        List<ProjectDocumentRecord> all = documentRepository.listTrashedByUser(userId, 1000, 0);
        int count = 0;
        for (ProjectDocumentRecord doc : all) {
            purgeRowAndUnreferencedFiles(doc, userId);
            count++;
        }
        return count;
    }

    private void sweepExpiredBestEffort(String userId) {
        try {
            Instant cutoff = Instant.now().minus(Duration.ofDays(properties.trashRetentionDays()));
            List<ProjectDocumentRecord> expired = documentRepository.listExpiredTrashed(userId, cutoff);
            for (ProjectDocumentRecord doc : expired) {
                purgeRowAndUnreferencedFiles(doc, userId);
            }
        } catch (Exception ex) {
            log.warn("Lazy trash retention sweep failed for userId={}: {}", userId, ex.getMessage());
        }
    }

    private void purgeRowAndUnreferencedFiles(ProjectDocumentRecord doc, String userId) {
        documentRepository.deleteHardByIdAndUser(doc.id(), userId);
        if (doc.storedRelpath() != null && documentRepository.countReferencesToStoredPath(doc.storedRelpath()) == 0) {
            deleteFileQuietly(doc.storedRelpath());
            if (doc.markdownRelpath() != null) {
                deleteFileQuietly(doc.markdownRelpath());
            }
        }
    }

    private void deleteFileQuietly(String relpath) {
        try {
            Files.deleteIfExists(fileStore.resolveRelativeSafe(relpath));
        } catch (IOException ex) {
            log.warn("Failed to remove purged file {}: {}", relpath, ex.getMessage());
        }
    }

    public record TrashListPage(List<ProjectDocumentRecord> documents, int total, int limit, int offset) {}

    public record RestoreResult(String outcome, ProjectDocumentService.DocumentView document) {}
}
