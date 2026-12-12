package com.waker.server.workspace;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.usage.WorkspaceChangesService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Manages thread artifacts: listing, inline preview / download, optimistic-lock text update, and ZIP archive export.
 */
@Service
public final class ArtifactService {

    private final ThreadWorkspaceAccessService threadAccess;
    private final WorkspaceFileStore fileStore;
    private final ObjectProvider<WorkspaceChangesService> workspaceChangesServiceProvider;
    private final ConcurrentHashMap<String, ReentrantLock> writeLocks = new ConcurrentHashMap<>();

    public ArtifactService(ThreadWorkspaceAccessService threadAccess, WorkspaceFileStore fileStore) {
        this(threadAccess, fileStore, null);
    }

    @Autowired
    public ArtifactService(
            ThreadWorkspaceAccessService threadAccess,
            WorkspaceFileStore fileStore,
            ObjectProvider<WorkspaceChangesService> workspaceChangesServiceProvider) {
        this.threadAccess = Objects.requireNonNull(threadAccess, "threadAccess must not be null");
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
        this.workspaceChangesServiceProvider = workspaceChangesServiceProvider;
    }

    public List<Map<String, Object>> listArtifacts(String threadId, String userId) {
        threadAccess.checkReadableIfExists(threadId, userId);
        List<Map<String, Object>> results = new ArrayList<>();
        collectUnder(threadId, "outputs", fileStore.threadArtifactsDir(threadId), results);
        collectUnder(threadId, "uploads", fileStore.threadUploadsDir(threadId), results);
        results.sort(Comparator.comparing(m -> String.valueOf(m.get("path"))));
        return results;
    }

    public ArtifactFile readArtifact(String threadId, String userId, String rawPath) {
        threadAccess.checkReadableIfExists(threadId, userId);
        return readArtifactInternal(threadId, rawPath);
    }

    public ArtifactFile readArtifactInternal(String threadId, String rawPath) {
        Path target = resolveArtifactPath(threadId, rawPath);
        if (!Files.isRegularFile(target)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Artifact not found: " + rawPath);
        }
        try {
            byte[] bytes = Files.readAllBytes(target);
            String filename = target.getFileName().toString();
            String mimeType = fileStore.detectMimeType(filename, bytes);
            String sha256 = fileStore.sha256Hex(bytes);
            return new ArtifactFile(filename, mimeType, bytes, sha256, fileStore.isActiveContentMime(mimeType));
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to read artifact", ex);
        }
    }

    public ArtifactUpdateResult updateTextArtifact(
            String threadId, String userId, String rawPath, String content, String expectedSha256) {
        threadAccess.ensureOwnedThread(threadId, userId);
        if (content == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Content must not be null");
        }
        Path target = resolveArtifactPath(threadId, rawPath);
        String lockKey = threadId + "::" + target;
        ReentrantLock lock = writeLocks.computeIfAbsent(lockKey, ignored -> new ReentrantLock());
        lock.lock();
        try {
            byte[] previousBytes = Files.isRegularFile(target) ? Files.readAllBytes(target) : null;
            if (expectedSha256 != null && !expectedSha256.isBlank()) {
                if (previousBytes == null) {
                    throw new WakerException(ErrorCode.CONFLICT, "Artifact does not exist for expected_sha256 check");
                }
                String currentSha = fileStore.sha256Hex(previousBytes);
                if (!currentSha.equalsIgnoreCase(expectedSha256.trim())) {
                    throw new WakerException(ErrorCode.CONFLICT, "Artifact changed concurrently");
                }
            }
            if (previousBytes != null && workspaceChangesServiceProvider != null) {
                WorkspaceChangesService changesService = workspaceChangesServiceProvider.getIfAvailable();
                if (changesService != null) {
                    changesService.captureBaselineIfAbsent(threadId, normalizeVirtualPath(rawPath), previousBytes);
                }
            }
            fileStore.ensureDirectory(target.getParent());
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            Files.write(target, bytes);
            return new ArtifactUpdateResult(
                    normalizeVirtualPath(rawPath), bytes.length, fileStore.sha256Hex(bytes), Instant.now());
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to update artifact", ex);
        } finally {
            lock.unlock();
        }
    }

    public byte[] buildZipArchive(String threadId, String userId) {
        threadAccess.checkReadableIfExists(threadId, userId);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            addDirToZip(fileStore.threadArtifactsDir(threadId), "outputs", zos);
            addDirToZip(fileStore.threadUploadsDir(threadId), "uploads", zos);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to build artifact zip archive", ex);
        }
        return baos.toByteArray();
    }

    public Path resolveArtifactPath(String threadId, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Artifact path must not be blank");
        }
        if (rawPath.indexOf('\0') >= 0) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid artifact path");
        }
        String cleaned = rawPath.replace('\\', '/').replaceAll("^/+", "");
        if (cleaned.startsWith("mnt/user-data/")) {
            cleaned = cleaned.substring("mnt/user-data/".length());
        }
        if (cleaned.startsWith("uploads/")) {
            return fileStore.resolveUnderDir(
                    fileStore.threadUploadsDir(threadId), cleaned.substring("uploads/".length()));
        }
        if (cleaned.startsWith("outputs/")) {
            return fileStore.resolveUnderDir(
                    fileStore.threadArtifactsDir(threadId), cleaned.substring("outputs/".length()));
        }
        return fileStore.resolveUnderDir(fileStore.threadArtifactsDir(threadId), cleaned);
    }

    private void collectUnder(String threadId, String prefix, Path dir, List<Map<String, Object>> out) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p)).forEach(p -> {
                try {
                    String rel = dir.relativize(p).toString().replace('\\', '/');
                    String fullRel = prefix + "/" + rel;
                    byte[] sample = Files.readAllBytes(p);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("path", fullRel);
                    item.put("filename", p.getFileName().toString());
                    item.put("size", sample.length);
                    item.put(
                            "mime_type",
                            fileStore.detectMimeType(p.getFileName().toString(), sample));
                    item.put("sha256", fileStore.sha256Hex(sample));
                    item.put("url", "/api/threads/" + threadId + "/artifacts/" + fullRel);
                    out.add(item);
                } catch (IOException ignored) {
                    // Skip unreadable transient files
                }
            });
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to walk artifacts directory", ex);
        }
    }

    private void addDirToZip(Path dir, String prefix, ZipOutputStream zos) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.filter(f -> Files.isRegularFile(f) && !Files.isSymbolicLink(f))
                    .toList()) {
                String entryName = prefix + "/" + dir.relativize(p).toString().replace('\\', '/');
                zos.putNextEntry(new ZipEntry(entryName));
                zos.write(Files.readAllBytes(p));
                zos.closeEntry();
            }
        }
    }

    private String normalizeVirtualPath(String rawPath) {
        return rawPath.replace('\\', '/').replaceAll("^/+", "");
    }

    public record ArtifactFile(String filename, String mimeType, byte[] bytes, String sha256, boolean activeContent) {}

    public record ArtifactUpdateResult(String path, long size, String sha256, Instant updatedAt) {}
}
