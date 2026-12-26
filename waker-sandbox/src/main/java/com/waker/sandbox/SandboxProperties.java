package com.waker.sandbox;

import java.nio.file.Path;

/**
 * Strongly-typed configuration for dual-mode (local guarded process / Docker container) workspace sandboxes.
 * Bound from Spring environment properties under {@code waker.runtime.sandbox.*}
 * via {@code WakerRuntimeProperties.SandboxConfigProperties}.
 */
public record SandboxProperties(
        String mode,
        String image,
        String platform,
        long memoryLimitBytes,
        long cpuQuota,
        long pidsLimit,
        String networkMode,
        int defaultTimeoutSeconds,
        int maxTimeoutSeconds,
        int maxOutputBytes,
        int maxFileBytes,
        long idleTtlSeconds,
        String workspaceRoot,
        String notesHostDir,
        String notesContainerPath,
        boolean notesReadOnly,
        String dockerHost) {

    public static final int DEFAULT_TIMEOUT_SECONDS = 60;
    public static final int MAX_TIMEOUT_SECONDS = 300;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024;
    public static final int DEFAULT_MAX_FILE_BYTES = 1024 * 1024;
    public static final long DEFAULT_MEMORY_LIMIT_BYTES = 512L * 1024 * 1024;
    public static final long MAX_ALLOWED_MEMORY_BYTES = 2L * 1024 * 1024 * 1024;
    public static final long DEFAULT_CPU_QUOTA = 100_000L;
    public static final long DEFAULT_PIDS_LIMIT = 128L;
    public static final long DEFAULT_IDLE_TTL_SECONDS = 1800L;
    public static final String DEFAULT_IMAGE = "python:3.12-slim";
    public static final String AUTO_PLATFORM = "auto";
    public static final String DEFAULT_PLATFORM = detectHostLinuxPlatform();
    public static final String DEFAULT_NETWORK_MODE = "none";
    public static final String DEFAULT_NOTES_CONTAINER_PATH = "/workspace/notes";
    public static final String DEFAULT_DOCKER_HOST = "unix:///var/run/docker.sock";

    public SandboxProperties {
        mode = (mode == null || mode.isBlank()) ? "local" : mode.trim().toLowerCase();
        image = (image == null || image.isBlank()) ? DEFAULT_IMAGE : image.trim();
        platform = normalizePlatform(platform);
        if (memoryLimitBytes <= 0) {
            memoryLimitBytes = DEFAULT_MEMORY_LIMIT_BYTES;
        }
        if (memoryLimitBytes > MAX_ALLOWED_MEMORY_BYTES) {
            memoryLimitBytes = MAX_ALLOWED_MEMORY_BYTES;
        }
        if (cpuQuota <= 0) {
            cpuQuota = DEFAULT_CPU_QUOTA;
        }
        if (pidsLimit <= 0) {
            pidsLimit = DEFAULT_PIDS_LIMIT;
        }
        networkMode = (networkMode == null || networkMode.isBlank()) ? DEFAULT_NETWORK_MODE : networkMode.trim();
        if (defaultTimeoutSeconds <= 0) {
            defaultTimeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        }
        if (maxTimeoutSeconds <= 0) {
            maxTimeoutSeconds = MAX_TIMEOUT_SECONDS;
        }
        if (defaultTimeoutSeconds > maxTimeoutSeconds) {
            defaultTimeoutSeconds = maxTimeoutSeconds;
        }
        if (maxOutputBytes <= 0) {
            maxOutputBytes = DEFAULT_MAX_OUTPUT_BYTES;
        }
        if (maxFileBytes <= 0) {
            maxFileBytes = DEFAULT_MAX_FILE_BYTES;
        }
        if (idleTtlSeconds <= 0) {
            idleTtlSeconds = DEFAULT_IDLE_TTL_SECONDS;
        }
        workspaceRoot = (workspaceRoot == null || workspaceRoot.isBlank())
                ? Path.of(System.getProperty("java.io.tmpdir"), "waker-sandboxes")
                        .toString()
                : workspaceRoot.trim();
        notesContainerPath = (notesContainerPath == null || notesContainerPath.isBlank())
                ? DEFAULT_NOTES_CONTAINER_PATH
                : notesContainerPath.trim();
        dockerHost = (dockerHost == null || dockerHost.isBlank()) ? DEFAULT_DOCKER_HOST : dockerHost.trim();
    }

    public static SandboxProperties defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder()
                .mode(mode)
                .image(image)
                .platform(platform)
                .memoryLimitBytes(memoryLimitBytes)
                .cpuQuota(cpuQuota)
                .pidsLimit(pidsLimit)
                .networkMode(networkMode)
                .defaultTimeoutSeconds(defaultTimeoutSeconds)
                .maxTimeoutSeconds(maxTimeoutSeconds)
                .maxOutputBytes(maxOutputBytes)
                .maxFileBytes(maxFileBytes)
                .idleTtlSeconds(idleTtlSeconds)
                .workspaceRoot(workspaceRoot)
                .notesHostDir(notesHostDir)
                .notesContainerPath(notesContainerPath)
                .notesReadOnly(notesReadOnly)
                .dockerHost(dockerHost);
    }

    public int clampTimeout(Integer requestedSeconds) {
        if (requestedSeconds == null || requestedSeconds <= 0) {
            return defaultTimeoutSeconds;
        }
        return Math.min(requestedSeconds, maxTimeoutSeconds);
    }

    public static String normalizePlatform(String configuredPlatform) {
        if (configuredPlatform == null || configuredPlatform.isBlank()) {
            return detectHostLinuxPlatform();
        }
        String trimmed = configuredPlatform.trim();
        if (AUTO_PLATFORM.equalsIgnoreCase(trimmed)) {
            return detectHostLinuxPlatform();
        }
        return trimmed;
    }

    public static String detectHostLinuxPlatform() {
        return resolveLinuxPlatform(System.getProperty("os.arch"));
    }

    static String resolveLinuxPlatform(String osArch) {
        if (osArch == null || osArch.isBlank()) {
            return "linux/amd64";
        }
        String normalized = osArch.trim().toLowerCase();
        if (normalized.contains("aarch64") || normalized.contains("arm64")) {
            return "linux/arm64";
        }
        if ("amd64".equals(normalized) || "x86_64".equals(normalized) || "x64".equals(normalized)) {
            return "linux/amd64";
        }
        if (normalized.startsWith("arm")) {
            return "linux/arm/v7";
        }
        return "linux/amd64";
    }

    public static final class Builder {
        private String mode = "local";
        private String image = DEFAULT_IMAGE;
        private String platform = DEFAULT_PLATFORM;
        private long memoryLimitBytes = DEFAULT_MEMORY_LIMIT_BYTES;
        private long cpuQuota = DEFAULT_CPU_QUOTA;
        private long pidsLimit = DEFAULT_PIDS_LIMIT;
        private String networkMode = DEFAULT_NETWORK_MODE;
        private int defaultTimeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        private int maxTimeoutSeconds = MAX_TIMEOUT_SECONDS;
        private int maxOutputBytes = DEFAULT_MAX_OUTPUT_BYTES;
        private int maxFileBytes = DEFAULT_MAX_FILE_BYTES;
        private long idleTtlSeconds = DEFAULT_IDLE_TTL_SECONDS;
        private String workspaceRoot;
        private String notesHostDir;
        private String notesContainerPath = DEFAULT_NOTES_CONTAINER_PATH;
        private boolean notesReadOnly = true;
        private String dockerHost = DEFAULT_DOCKER_HOST;

        private Builder() {}

        public Builder mode(String mode) {
            this.mode = mode;
            return this;
        }

        public Builder image(String image) {
            this.image = image;
            return this;
        }

        public Builder platform(String platform) {
            this.platform = platform;
            return this;
        }

        public Builder memoryLimitBytes(long memoryLimitBytes) {
            this.memoryLimitBytes = memoryLimitBytes;
            return this;
        }

        public Builder cpuQuota(long cpuQuota) {
            this.cpuQuota = cpuQuota;
            return this;
        }

        public Builder pidsLimit(long pidsLimit) {
            this.pidsLimit = pidsLimit;
            return this;
        }

        public Builder networkMode(String networkMode) {
            this.networkMode = networkMode;
            return this;
        }

        public Builder defaultTimeoutSeconds(int defaultTimeoutSeconds) {
            this.defaultTimeoutSeconds = defaultTimeoutSeconds;
            return this;
        }

        public Builder maxTimeoutSeconds(int maxTimeoutSeconds) {
            this.maxTimeoutSeconds = maxTimeoutSeconds;
            return this;
        }

        public Builder maxOutputBytes(int maxOutputBytes) {
            this.maxOutputBytes = maxOutputBytes;
            return this;
        }

        public Builder maxFileBytes(int maxFileBytes) {
            this.maxFileBytes = maxFileBytes;
            return this;
        }

        public Builder idleTtlSeconds(long idleTtlSeconds) {
            this.idleTtlSeconds = idleTtlSeconds;
            return this;
        }

        public Builder workspaceRoot(String workspaceRoot) {
            this.workspaceRoot = workspaceRoot;
            return this;
        }

        public Builder notesHostDir(String notesHostDir) {
            this.notesHostDir = notesHostDir;
            return this;
        }

        public Builder notesContainerPath(String notesContainerPath) {
            this.notesContainerPath = notesContainerPath;
            return this;
        }

        public Builder notesReadOnly(boolean notesReadOnly) {
            this.notesReadOnly = notesReadOnly;
            return this;
        }

        public Builder dockerHost(String dockerHost) {
            this.dockerHost = dockerHost;
            return this;
        }

        public SandboxProperties build() {
            return new SandboxProperties(
                    mode,
                    image,
                    platform,
                    memoryLimitBytes,
                    cpuQuota,
                    pidsLimit,
                    networkMode,
                    defaultTimeoutSeconds,
                    maxTimeoutSeconds,
                    maxOutputBytes,
                    maxFileBytes,
                    idleTtlSeconds,
                    workspaceRoot,
                    notesHostDir,
                    notesContainerPath,
                    notesReadOnly,
                    dockerHost);
        }
    }
}
