package com.waker.server.workspace;

/**
 * Pluggable object storage SPI for Waker project bookshelves, thread uploads, and artifacts.
 *
 * <p>Single-instance deployments default to {@link LocalWorkspaceStorageBackend} (filesystem-backed
 * with strict path traversal and symlink escape protection). Stateless multi-replica deployments can
 * register a custom Spring {@code @Bean} implementing this contract (e.g. backed by S3 / MinIO / OSS).
 */
public interface WorkspaceStorageBackend {

    /**
     * Identifier of the active storage backend (e.g. {@code "local"} or {@code "s3"}).
     */
    String backendType();

    /**
     * Stores {@code content} under a validated workspace-relative {@code objectKey}, creating intermediate
     * prefixes/directories as needed.
     */
    void putBytes(String objectKey, byte[] content);

    /**
     * Reads the full payload stored at {@code objectKey}.
     */
    byte[] readBytes(String objectKey);

    /**
     * Checks whether an object currently exists at {@code objectKey}.
     */
    boolean exists(String objectKey);

    /**
     * Deletes the object at {@code objectKey} if present.
     *
     * @return {@code true} if an existing object was deleted
     */
    boolean deleteIfExists(String objectKey);
}
