package com.waker.server.workspace;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * Manages thread-scoped file uploads with size/count guardrails and Markdown companion conversion.
 */
@Service
public final class UploadService {

    private final ThreadWorkspaceAccessService threadAccess;
    private final WorkspaceFileStore fileStore;
    private final WorkspaceStorageProperties properties;
    private final ConcurrentHashMap<String, ReentrantLock> uploadLocks = new ConcurrentHashMap<>();

    public UploadService(
            ThreadWorkspaceAccessService threadAccess,
            WorkspaceFileStore fileStore,
            WorkspaceStorageProperties properties) {
        this.threadAccess = Objects.requireNonNull(threadAccess, "threadAccess must not be null");
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
        this.properties = properties == null ? WorkspaceStorageProperties.defaults() : properties;
    }

    public Map<String, Object> limits() {
        return Map.of(
                "max_files", properties.maxUploadFiles(),
                "max_file_size", properties.maxUploadFileBytes(),
                "max_total_size", properties.maxUploadTotalBytes());
    }

    public UploadBatchResult upload(String threadId, String userId, List<MultipartFile> files) {
        threadAccess.ensureOwnedThread(threadId, userId);
        if (files == null || files.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "At least one file is required");
        }
        if (files.size() > properties.maxUploadFiles()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Too many files; maximum allowed is " + properties.maxUploadFiles());
        }

        long totalSize = 0L;
        for (MultipartFile file : files) {
            if (file == null) {
                continue;
            }
            if (file.getSize() > properties.maxUploadFileBytes()) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "File exceeds max_file_size: " + file.getOriginalFilename());
            }
            totalSize += file.getSize();
        }
        if (totalSize > properties.maxUploadTotalBytes()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Total upload size exceeds limit");
        }

        ReentrantLock lock = uploadLocks.computeIfAbsent(threadId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Path uploadsDir = fileStore.threadUploadsDir(threadId);
            fileStore.ensureDirectory(uploadsDir);

            List<Map<String, Object>> uploaded = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (MultipartFile file : files) {
                if (file == null || file.isEmpty()) {
                    skipped.add(file == null ? "empty" : String.valueOf(file.getOriginalFilename()));
                    continue;
                }
                String originalName = file.getOriginalFilename();
                String safeName = claimUniqueFilename(uploadsDir, originalName);
                Path dst = fileStore.resolveUnderDir(uploadsDir, safeName);
                try {
                    byte[] bytes = file.getBytes();
                    Files.write(dst, bytes);
                    String mdFile = null;
                    String mdPath = null;
                    String mdVirtualPath = null;
                    String mdArtifactUrl = null;
                    if (fileStore.isConvertibleToMarkdown(safeName, bytes)
                            && !safeName.toLowerCase(Locale.ROOT).endsWith(".md")) {
                        String mdName = safeName + ".md";
                        Path mdDst = fileStore.resolveUnderDir(uploadsDir, mdName);
                        String mdText = fileStore.convertToMarkdown(safeName, bytes);
                        Files.writeString(mdDst, mdText, StandardCharsets.UTF_8);
                        mdFile = mdName;
                        mdPath = mdDst.toString();
                        mdVirtualPath = "/mnt/user-data/uploads/" + mdName;
                        mdArtifactUrl = "/api/threads/" + threadId + "/artifacts/uploads/" + mdName;
                    }
                    uploaded.add(buildFileInfo(
                            threadId,
                            safeName,
                            originalName,
                            dst,
                            bytes.length,
                            mdFile,
                            mdPath,
                            mdVirtualPath,
                            mdArtifactUrl));
                } catch (IOException ex) {
                    throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to store upload: " + safeName, ex);
                }
            }
            return new UploadBatchResult(true, uploaded, "Uploaded " + uploaded.size() + " file(s)", skipped);
        } finally {
            lock.unlock();
        }
    }

    public List<Map<String, Object>> list(String threadId, String userId) {
        threadAccess.checkReadableIfExists(threadId, userId);
        Path uploadsDir = fileStore.threadUploadsDir(threadId);
        if (!Files.isDirectory(uploadsDir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(uploadsDir)) {
            return stream.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .map(p -> toExistingFileInfo(threadId, p))
                    .toList();
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to list uploads", ex);
        }
    }

    public void delete(String threadId, String userId, String filename) {
        threadAccess.checkReadableIfExists(threadId, userId);
        Path uploadsDir = fileStore.threadUploadsDir(threadId);
        Path target = fileStore.resolveUnderDir(uploadsDir, filename);
        if (!Files.isRegularFile(target)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Uploaded file not found: " + filename);
        }
        ReentrantLock lock = uploadLocks.computeIfAbsent(threadId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Files.deleteIfExists(target);
            Path companion = uploadsDir.resolve(target.getFileName() + ".md").normalize();
            if (companion.startsWith(uploadsDir) && !Files.isSymbolicLink(companion)) {
                Files.deleteIfExists(companion);
            }
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to delete uploaded file", ex);
        } finally {
            lock.unlock();
        }
    }

    private Map<String, Object> toExistingFileInfo(String threadId, Path path) {
        try {
            String name = path.getFileName().toString();
            long size = Files.size(path);
            double modified = Files.getLastModifiedTime(path).toMillis() / 1000.0;
            Map<String, Object> info = buildFileInfo(threadId, name, name, path, size, null, null, null, null);
            info.put("modified", modified);
            return info;
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to inspect upload metadata", ex);
        }
    }

    private Map<String, Object> buildFileInfo(
            String threadId,
            String filename,
            String originalFilename,
            Path path,
            long size,
            String mdFile,
            String mdPath,
            String mdVirtualPath,
            String mdArtifactUrl) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("filename", filename);
        info.put("size", size);
        info.put("path", path.toString());
        info.put("virtual_path", "/mnt/user-data/uploads/" + filename);
        info.put("artifact_url", "/api/threads/" + threadId + "/artifacts/uploads/" + filename);
        String ext = fileStore.extensionOf(filename);
        info.put("extension", ext.isEmpty() ? null : "." + ext);
        info.put("original_filename", originalFilename);
        info.put("markdown_file", mdFile);
        info.put("markdown_path", mdPath);
        info.put("markdown_virtual_path", mdVirtualPath);
        info.put("markdown_artifact_url", mdArtifactUrl);
        return info;
    }

    private String claimUniqueFilename(Path dir, String rawName) {
        String safe = fileStore.normalizeFilename(rawName);
        if (!Files.exists(dir.resolve(safe))) {
            return safe;
        }
        int dot = safe.lastIndexOf('.');
        String stem = dot > 0 ? safe.substring(0, dot) : safe;
        String ext = dot > 0 ? safe.substring(dot) : "";
        for (int i = 1; i <= 1000; i++) {
            String candidate = stem + "_" + i + ext;
            if (!Files.exists(dir.resolve(candidate))) {
                return candidate;
            }
        }
        return UUID.randomUUID() + ext;
    }

    public record UploadBatchResult(
            boolean success, List<Map<String, Object>> files, String message, List<String> skippedFiles) {}
}
