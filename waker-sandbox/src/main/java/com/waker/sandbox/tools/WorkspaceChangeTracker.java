package com.waker.sandbox.tools;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tracks workspace file mutations (CREATED, MODIFIED, DELETED) produced by built-in file tools.
 */
public final class WorkspaceChangeTracker {

    public enum ChangeType {
        CREATED,
        MODIFIED,
        DELETED
    }

    public record WorkspaceChange(String workspaceId, String path, ChangeType type, Instant timestamp) {}

    private final CopyOnWriteArrayList<WorkspaceChange> changes = new CopyOnWriteArrayList<>();

    public void record(String relativePath, ChangeType type) {
        record(null, relativePath, type);
    }

    public void record(String workspaceId, String relativePath, ChangeType type) {
        if (relativePath == null || type == null) {
            return;
        }
        changes.add(new WorkspaceChange(workspaceId, relativePath, type, Instant.now()));
    }

    public List<WorkspaceChange> snapshot() {
        return List.copyOf(changes);
    }

    public List<WorkspaceChange> snapshot(String workspaceId) {
        if (workspaceId == null) {
            return snapshot();
        }
        return changes.stream()
                .filter(change -> workspaceId.equals(change.workspaceId()))
                .toList();
    }

    public void clear() {
        changes.clear();
    }
}
