package com.waker.server.workspace;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Strongly-typed configuration for project workspaces, uploads, artifacts, trash, suggestions, and input polish.
 */
@ConfigurationProperties(prefix = "waker.workspace")
public record WorkspaceStorageProperties(
        String dataDir,
        int maxUploadFiles,
        long maxUploadFileBytes,
        long maxUploadTotalBytes,
        int instructionsMaxBytes,
        int trashRetentionDays,
        Boolean suggestionsEnabled,
        int maxSuggestions,
        Boolean inputPolishEnabled,
        int inputPolishMaxChars) {

    @ConstructorBinding
    public WorkspaceStorageProperties {
        dataDir = (dataDir == null || dataDir.isBlank()) ? ".waker/workspace-data" : dataDir.trim();
        maxUploadFiles = maxUploadFiles <= 0 ? 10 : maxUploadFiles;
        maxUploadFileBytes = maxUploadFileBytes <= 0 ? 50L * 1024 * 1024 : maxUploadFileBytes;
        maxUploadTotalBytes = maxUploadTotalBytes <= 0 ? 100L * 1024 * 1024 : maxUploadTotalBytes;
        instructionsMaxBytes = instructionsMaxBytes <= 0 ? 16384 : instructionsMaxBytes;
        trashRetentionDays = trashRetentionDays <= 0 ? 30 : trashRetentionDays;
        if (suggestionsEnabled == null) {
            suggestionsEnabled = Boolean.TRUE;
        }
        maxSuggestions = maxSuggestions <= 0 ? 3 : Math.min(maxSuggestions, 6);
        if (inputPolishEnabled == null) {
            inputPolishEnabled = Boolean.TRUE;
        }
        inputPolishMaxChars = inputPolishMaxChars <= 0 ? 4000 : inputPolishMaxChars;
    }

    public boolean isSuggestionsEnabled() {
        return Boolean.TRUE.equals(suggestionsEnabled);
    }

    public boolean isInputPolishEnabled() {
        return Boolean.TRUE.equals(inputPolishEnabled);
    }

    public static WorkspaceStorageProperties defaults() {
        return new WorkspaceStorageProperties(
                ".waker/workspace-data", 10, 50L * 1024 * 1024, 100L * 1024 * 1024, 16384, 30, true, 3, true, 4000);
    }
}
