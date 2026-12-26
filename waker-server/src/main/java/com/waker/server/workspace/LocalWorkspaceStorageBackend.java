package com.waker.server.workspace;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/**
 * Default local filesystem {@link WorkspaceStorageBackend} delegating path validation and
 * anti-symlink-escape checks to {@link WorkspaceFileStore}.
 */
@Component
@ConditionalOnMissingBean(WorkspaceStorageBackend.class)
public final class LocalWorkspaceStorageBackend implements WorkspaceStorageBackend {

    private final WorkspaceFileStore fileStore;

    public LocalWorkspaceStorageBackend(WorkspaceFileStore fileStore) {
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
    }

    @Override
    public String backendType() {
        return "local";
    }

    @Override
    public void putBytes(String objectKey, byte[] content) {
        Objects.requireNonNull(content, "content must not be null");
        Path target = fileStore.resolveRelativeSafe(objectKey);
        Path parent = target.getParent();
        if (parent != null) {
            fileStore.ensureDirectory(parent);
        }
        try {
            Files.write(target, content);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to write workspace object: " + objectKey, ex);
        }
    }

    @Override
    public byte[] readBytes(String objectKey) {
        Path target = fileStore.resolveRelativeSafe(objectKey);
        if (!Files.isRegularFile(target)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Workspace object not found: " + objectKey);
        }
        try {
            return Files.readAllBytes(target);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to read workspace object: " + objectKey, ex);
        }
    }

    @Override
    public boolean exists(String objectKey) {
        Path target = fileStore.resolveRelativeSafe(objectKey);
        return Files.isRegularFile(target);
    }

    @Override
    public boolean deleteIfExists(String objectKey) {
        Path target = fileStore.resolveRelativeSafe(objectKey);
        try {
            return Files.deleteIfExists(target);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to delete workspace object: " + objectKey, ex);
        }
    }
}
