package com.waker.storage.project;

import java.time.Instant;

/**
 * Persistent project document row from {@code project_documents}, including recoverable trash metadata.
 */
public record ProjectDocumentRecord(
        String id,
        String projectId,
        String userId,
        String name,
        long sizeBytes,
        String sha256,
        String mimeType,
        String storedRelpath,
        String markdownRelpath,
        String summary,
        String sourceThreadId,
        String sourceKind,
        String sourceName,
        Instant trashedAt,
        String trashOriginProjectId,
        String trashOriginProjectName,
        Instant createdAt,
        Instant updatedAt) {

    public boolean isTrashed() {
        return trashedAt != null;
    }
}
