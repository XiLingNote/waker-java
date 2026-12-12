package com.waker.server.workspace;

import com.waker.runtime.agent.ThreadWorkspaceBridge;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Bridges {@link WorkspaceFileStore} thread directories ({@code uploads/} and {@code outputs/}) with each
 * employee's sandbox workspace directory ({@code <sandboxRoot>/<employeeId>/}), placing per-thread files under
 * {@code threads/<threadSegment>/uploads/} and {@code threads/<threadSegment>/outputs/} while also incrementally
 * exporting newly created/updated files under {@code outputs/}.
 *
 * <p>All copies reject symbolic links and enforce virtual-thread-safe per-thread {@link ReentrantLock}
 * serialization plus tenant ownership checks via {@link ThreadWorkspaceAccessService}.
 */
@Component
public final class ThreadSandboxWorkspaceBridge implements ThreadWorkspaceBridge {

    private static final Logger log = LoggerFactory.getLogger(ThreadSandboxWorkspaceBridge.class);
    private static final long MAX_SYNC_FILE_BYTES = 50L * 1024 * 1024;
    private static final int MAX_INLINE_PREVIEW_CHARS = 6000;
    private static final int MAX_LISTED_FILES = 30;
    private static final int MAX_WORKSPACE_FALLBACK_DEPTH = 4;
    private static final String SHARED_OUTPUTS_PREFIX = "outputs::";
    private static final String WORKSPACE_FALLBACK_PREFIX = "workspace::";
    private static final Set<String> IGNORED_WORKSPACE_DIRS = Set.of(
            "threads", "outputs", "node_modules", "__pycache__", "target", "dist", "build", "venv", ".venv", ".git");
    private static final Set<String> FALLBACK_DELIVERABLE_EXTENSIONS = Set.of(
            "html", "htm", "css", "js", "mjs", "svg", "png", "jpg", "jpeg", "webp", "gif", "pdf", "md", "txt", "csv",
            "tsv", "json", "xml", "pptx", "docx", "xlsx", "zip");

    private final WorkspaceFileStore fileStore;
    private final ThreadWorkspaceAccessService threadAccess;
    private final ConcurrentHashMap<String, ReentrantLock> syncLocks = new ConcurrentHashMap<>();

    public ThreadSandboxWorkspaceBridge(
            WorkspaceFileStore fileStore, ObjectProvider<ThreadWorkspaceAccessService> threadAccessProvider) {
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
        this.threadAccess = threadAccessProvider == null ? null : threadAccessProvider.getIfAvailable();
    }

    @Override
    public PrepareResult prepareBeforeCall(
            String threadId, String userId, String employeeId, Path employeeSandbox, boolean hasSandboxTools) {
        String safeThreadId = trySanitizeThreadId(threadId);
        if (safeThreadId == null || employeeSandbox == null) {
            return PrepareResult.empty();
        }
        if (!canAccessThread(safeThreadId, userId)) {
            return PrepareResult.empty();
        }

        String threadSegment = fileStore.threadDirSegment(safeThreadId);
        Path normalizedWorkspace = employeeSandbox.toAbsolutePath().normalize();
        Path threadUploadsSrc = fileStore.threadUploadsDir(safeThreadId);
        Path threadOutputsSrc = fileStore.threadArtifactsDir(safeThreadId);
        Path sandboxThreadRoot =
                normalizedWorkspace.resolve("threads").resolve(threadSegment).normalize();
        if (!sandboxThreadRoot.startsWith(normalizedWorkspace)) {
            return PrepareResult.empty();
        }

        Path sandboxUploadsDir = sandboxThreadRoot.resolve("uploads");
        Path sandboxOutputsDir = sandboxThreadRoot.resolve("outputs");
        Path sharedOutputsDir = normalizedWorkspace.resolve("outputs");

        ReentrantLock lock = lockFor(employeeId, threadSegment);
        lock.lock();
        try {
            List<FileEntry> syncedUploads = List.of();
            if (Files.isDirectory(threadUploadsSrc)) {
                syncDirectory(threadUploadsSrc, sandboxUploadsDir);
                syncedUploads = listRegularFiles(threadUploadsSrc);
            }
            if (Files.isDirectory(threadOutputsSrc)) {
                syncDirectory(threadOutputsSrc, sandboxOutputsDir);
            } else if (hasSandboxTools) {
                try {
                    Files.createDirectories(sandboxOutputsDir);
                } catch (IOException ex) {
                    log.debug(
                            "Unable to pre-create sandbox thread outputs directory {}: {}",
                            sandboxOutputsDir,
                            ex.getMessage());
                }
            }
            Map<String, String> preExistingSnapshot = new LinkedHashMap<>();
            snapshotDirectory(sharedOutputsDir, SHARED_OUTPUTS_PREFIX, preExistingSnapshot);
            snapshotWorkspaceFallbackDeliverables(normalizedWorkspace, preExistingSnapshot);

            Optional<String> promptBlock = buildWorkspacePrompt(
                    safeThreadId,
                    threadSegment,
                    threadUploadsSrc,
                    syncedUploads,
                    listRegularFiles(threadOutputsSrc),
                    hasSandboxTools);
            return new PrepareResult(promptBlock, preExistingSnapshot);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int syncOutputsAfterCall(
            String threadId,
            String userId,
            String employeeId,
            Path employeeSandbox,
            Map<String, String> preExistingOutputsSnapshot) {
        String safeThreadId = trySanitizeThreadId(threadId);
        if (safeThreadId == null || employeeSandbox == null) {
            return 0;
        }
        if (!canAccessThread(safeThreadId, userId)) {
            return 0;
        }

        String threadSegment = fileStore.threadDirSegment(safeThreadId);
        Path normalizedWorkspace = employeeSandbox.toAbsolutePath().normalize();
        Path sandboxThreadOutputs = normalizedWorkspace
                .resolve("threads")
                .resolve(threadSegment)
                .resolve("outputs")
                .normalize();
        if (!sandboxThreadOutputs.startsWith(normalizedWorkspace)) {
            return 0;
        }
        Path sharedOutputsDir = normalizedWorkspace.resolve("outputs").normalize();
        Path threadArtifactsDst = fileStore.threadArtifactsDir(safeThreadId);

        ReentrantLock lock = lockFor(employeeId, threadSegment);
        lock.lock();
        try {
            int copied = 0;
            Map<String, String> baseline = preExistingOutputsSnapshot == null ? Map.of() : preExistingOutputsSnapshot;
            if (Files.isDirectory(sandboxThreadOutputs)) {
                copied += syncDirectory(sandboxThreadOutputs, threadArtifactsDst);
            }
            if (Files.isDirectory(sharedOutputsDir)) {
                copied += syncChangedFiles(sharedOutputsDir, threadArtifactsDst, baseline, SHARED_OUTPUTS_PREFIX);
            }
            copied += syncChangedWorkspaceDeliverables(
                    normalizedWorkspace, sandboxThreadOutputs, threadArtifactsDst, baseline);
            if (copied > 0 && userId != null && !userId.isBlank() && threadAccess != null) {
                try {
                    threadAccess.ensureOwnedThread(safeThreadId, userId);
                } catch (RuntimeException ex) {
                    log.debug(
                            "Failed to ensure owned thread {} after artifact sync: {}", safeThreadId, ex.getMessage());
                }
            }
            return copied;
        } finally {
            lock.unlock();
        }
    }

    private boolean canAccessThread(String safeThreadId, String userId) {
        if (threadAccess == null || userId == null || userId.isBlank()) {
            return true;
        }
        try {
            threadAccess.checkReadableIfExists(safeThreadId, userId);
            return true;
        } catch (RuntimeException ex) {
            log.warn(
                    "Rejected cross-tenant workspace sync for threadId={} userId={}: {}",
                    safeThreadId,
                    userId,
                    ex.getMessage());
            return false;
        }
    }

    private Optional<String> buildWorkspacePrompt(
            String threadId,
            String threadSegment,
            Path threadUploadsSrc,
            List<FileEntry> uploads,
            List<FileEntry> existingOutputs,
            boolean hasSandboxTools) {
        if (!hasSandboxTools && uploads.isEmpty() && existingOutputs.isEmpty()) {
            return Optional.empty();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("<thread_workspace>\n");
        sb.append("Thread ID: ").append(threadId).append("\n");
        if (hasSandboxTools) {
            sb.append("Sandbox thread uploads directory: threads/")
                    .append(threadSegment)
                    .append("/uploads/\n");
            sb.append("Sandbox thread outputs directory (preferred for downloadable artifacts): threads/")
                    .append(threadSegment)
                    .append("/outputs/ (files written to outputs/ are also exported automatically)\n");
            sb.append("Deliverable & HTML Artifact Rules:\n");
            sb.append(
                            "- When asked to create, generate, or export an HTML page, interactive visualization, report, "
                                    + "chart, or file deliverable, ALWAYS write the complete file using write_file into threads/")
                    .append(threadSegment)
                    .append("/outputs/ (e.g. threads/")
                    .append(threadSegment)
                    .append("/outputs/index.html) instead of only pasting code in chat.\n");
            sb.append("- For HTML pages, prefer a self-contained single HTML file (inline CSS/JS) or place local "
                            + "CSS/JS/image assets alongside it in threads/")
                    .append(threadSegment)
                    .append("/outputs/ so the built-in HTML preview renders immediately.\n");
            sb.append("- After writing the file, report the saved filename and a concise summary so the user can "
                    + "preview or download it directly in the artifact panel.\n");
        }
        if (!uploads.isEmpty()) {
            sb.append("Uploaded files:\n");
            int count = 0;
            for (FileEntry entry : uploads) {
                if (count++ >= MAX_LISTED_FILES) {
                    sb.append("- ... (")
                            .append(uploads.size() - MAX_LISTED_FILES)
                            .append(" more)\n");
                    break;
                }
                if (hasSandboxTools) {
                    sb.append("- threads/")
                            .append(threadSegment)
                            .append("/uploads/")
                            .append(entry.relativePath())
                            .append(" (")
                            .append(entry.sizeBytes())
                            .append(" bytes)\n");
                } else {
                    sb.append("- ")
                            .append(entry.relativePath())
                            .append(" (")
                            .append(entry.sizeBytes())
                            .append(" bytes)\n");
                }
            }
            if (!hasSandboxTools) {
                appendInlinePreviews(sb, threadUploadsSrc, uploads);
            }
        }
        if (!existingOutputs.isEmpty() && hasSandboxTools) {
            sb.append("Existing thread artifacts:\n");
            int count = 0;
            for (FileEntry entry : existingOutputs) {
                if (count++ >= MAX_LISTED_FILES) {
                    break;
                }
                sb.append("- threads/")
                        .append(threadSegment)
                        .append("/outputs/")
                        .append(entry.relativePath())
                        .append(" (")
                        .append(entry.sizeBytes())
                        .append(" bytes)\n");
            }
        }
        sb.append("</thread_workspace>");
        return Optional.of(sb.toString());
    }

    private void appendInlinePreviews(StringBuilder sb, Path uploadsDir, List<FileEntry> uploads) {
        int remaining = MAX_INLINE_PREVIEW_CHARS;
        for (FileEntry entry : uploads) {
            if (remaining <= 200) {
                break;
            }
            if (entry.sizeBytes() == 0 || entry.sizeBytes() > 256 * 1024) {
                continue;
            }
            if (!entry.relativePath().endsWith(".md")
                    && Files.isRegularFile(uploadsDir.resolve(entry.relativePath() + ".md"))) {
                continue;
            }
            try {
                Path file = fileStore.resolveUnderDir(uploadsDir, entry.relativePath());
                if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(file);
                if (!fileStore.isConvertibleToMarkdown(entry.relativePath(), bytes)) {
                    continue;
                }
                String text = new String(bytes, StandardCharsets.UTF_8).trim();
                if (text.isEmpty()) {
                    continue;
                }
                sb.append("\n--- Uploaded File Preview: ")
                        .append(entry.relativePath())
                        .append(" ---\n");
                if (text.length() > remaining) {
                    sb.append(text, 0, remaining).append("\n...[truncated]\n");
                    remaining = 0;
                } else {
                    sb.append(text).append("\n");
                    remaining -= text.length();
                }
            } catch (Exception ignored) {
                // Skip unreadable or binary uploads
            }
        }
    }

    private int syncDirectory(Path sourceDir, Path targetDir) {
        if (!Files.isDirectory(sourceDir) || Files.isSymbolicLink(sourceDir)) {
            return 0;
        }
        Path normalizedSrc = sourceDir.toAbsolutePath().normalize();
        Path normalizedDst = targetDir.toAbsolutePath().normalize();
        int copied = 0;
        try (Stream<Path> walk = Files.walk(normalizedSrc)) {
            List<Path> files = walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p))
                    .toList();
            for (Path srcFile : files) {
                if (hasSymlinkBetween(normalizedSrc, srcFile)) {
                    continue;
                }
                long size = Files.size(srcFile);
                if (size > MAX_SYNC_FILE_BYTES) {
                    continue;
                }
                String rel = normalizedSrc.relativize(srcFile).toString().replace('\\', '/');
                Path dstFile = normalizedDst.resolve(rel).normalize();
                if (!dstFile.startsWith(normalizedDst) || Files.isSymbolicLink(dstFile)) {
                    continue;
                }
                if (needsCopy(srcFile, dstFile, size)) {
                    Files.createDirectories(dstFile.getParent());
                    Files.copy(
                            srcFile, dstFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    copied++;
                }
            }
        } catch (IOException ex) {
            log.debug("Failed syncing directory {} -> {}: {}", sourceDir, targetDir, ex.getMessage());
        }
        return copied;
    }

    private int syncChangedFiles(Path sourceDir, Path targetDir, Map<String, String> baseline, String snapshotPrefix) {
        if (!Files.isDirectory(sourceDir) || Files.isSymbolicLink(sourceDir)) {
            return 0;
        }
        Path normalizedSrc = sourceDir.toAbsolutePath().normalize();
        Path normalizedDst = targetDir.toAbsolutePath().normalize();
        int copied = 0;
        try (Stream<Path> walk = Files.walk(normalizedSrc)) {
            List<Path> files = walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p))
                    .toList();
            for (Path srcFile : files) {
                if (hasSymlinkBetween(normalizedSrc, srcFile)) {
                    continue;
                }
                long size = Files.size(srcFile);
                if (size > MAX_SYNC_FILE_BYTES) {
                    continue;
                }
                String rel = normalizedSrc.relativize(srcFile).toString().replace('\\', '/');
                String currentSig = fileSignature(srcFile, size);
                String previousSig = baseline.containsKey(snapshotPrefix + rel)
                        ? baseline.get(snapshotPrefix + rel)
                        : baseline.get(rel);
                if (Objects.equals(previousSig, currentSig)) {
                    continue;
                }
                Path dstFile = normalizedDst.resolve(rel).normalize();
                if (!dstFile.startsWith(normalizedDst) || Files.isSymbolicLink(dstFile)) {
                    continue;
                }
                if (needsCopy(srcFile, dstFile, size)) {
                    Files.createDirectories(dstFile.getParent());
                    Files.copy(
                            srcFile, dstFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    copied++;
                }
            }
        } catch (IOException ex) {
            log.debug("Failed syncing changed outputs {} -> {}: {}", sourceDir, targetDir, ex.getMessage());
        }
        return copied;
    }

    private int syncChangedWorkspaceDeliverables(
            Path workspaceRoot, Path sandboxThreadOutputs, Path targetDir, Map<String, String> baseline) {
        if (!Files.isDirectory(workspaceRoot) || Files.isSymbolicLink(workspaceRoot)) {
            return 0;
        }
        Path normalizedRoot = workspaceRoot.toAbsolutePath().normalize();
        Path normalizedDst = targetDir.toAbsolutePath().normalize();
        Path normalizedThreadOutputs = sandboxThreadOutputs == null
                ? null
                : sandboxThreadOutputs.toAbsolutePath().normalize();
        int copied = 0;
        try (Stream<Path> walk = Files.walk(normalizedRoot, MAX_WORKSPACE_FALLBACK_DEPTH)) {
            List<Path> files = walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p))
                    .toList();
            for (Path srcFile : files) {
                if (hasSymlinkBetween(normalizedRoot, srcFile)) {
                    continue;
                }
                String rel = normalizedRoot.relativize(srcFile).toString().replace('\\', '/');
                if (!isWorkspaceFallbackDeliverable(rel)) {
                    continue;
                }
                long size = Files.size(srcFile);
                if (size > MAX_SYNC_FILE_BYTES) {
                    continue;
                }
                String currentSig = fileSignature(srcFile, size);
                if (Objects.equals(baseline.get(WORKSPACE_FALLBACK_PREFIX + rel), currentSig)) {
                    continue;
                }
                if (normalizedThreadOutputs != null
                        && Files.isRegularFile(
                                normalizedThreadOutputs.resolve(rel).normalize())) {
                    continue;
                }
                Path dstFile = normalizedDst.resolve(rel).normalize();
                if (!dstFile.startsWith(normalizedDst) || Files.isSymbolicLink(dstFile)) {
                    continue;
                }
                if (needsCopy(srcFile, dstFile, size)) {
                    Files.createDirectories(dstFile.getParent());
                    Files.copy(
                            srcFile, dstFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    copied++;
                }
            }
        } catch (IOException ex) {
            log.debug(
                    "Failed syncing workspace fallback deliverables {} -> {}: {}",
                    workspaceRoot,
                    targetDir,
                    ex.getMessage());
        }
        return copied;
    }

    private void snapshotDirectory(Path dir, String prefix, Map<String, String> target) {
        if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) {
            return;
        }
        Path normalized = dir.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(normalized)) {
            walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p)).forEach(p -> {
                if (hasSymlinkBetween(normalized, p)) {
                    return;
                }
                try {
                    String rel = normalized.relativize(p).toString().replace('\\', '/');
                    target.put(prefix + rel, fileSignature(p, Files.size(p)));
                } catch (IOException ignored) {
                    // Skip unreadable transient files
                }
            });
        } catch (IOException ignored) {
            // Ignore unreadable directory
        }
    }

    private void snapshotWorkspaceFallbackDeliverables(Path workspaceRoot, Map<String, String> target) {
        if (!Files.isDirectory(workspaceRoot) || Files.isSymbolicLink(workspaceRoot)) {
            return;
        }
        Path normalized = workspaceRoot.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(normalized, MAX_WORKSPACE_FALLBACK_DEPTH)) {
            walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p)).forEach(p -> {
                if (hasSymlinkBetween(normalized, p)) {
                    return;
                }
                try {
                    String rel = normalized.relativize(p).toString().replace('\\', '/');
                    if (!isWorkspaceFallbackDeliverable(rel)) {
                        return;
                    }
                    target.put(WORKSPACE_FALLBACK_PREFIX + rel, fileSignature(p, Files.size(p)));
                } catch (IOException ignored) {
                    // Skip unreadable transient files
                }
            });
        } catch (IOException ignored) {
            // Ignore unreadable directory
        }
    }

    private static boolean isWorkspaceFallbackDeliverable(String relPath) {
        if (relPath == null || relPath.isBlank()) {
            return false;
        }
        String[] parts = relPath.split("/");
        for (int i = 0; i < parts.length; i++) {
            String segment = parts[i];
            if (segment.isEmpty() || segment.startsWith(".")) {
                return false;
            }
            if (i < parts.length - 1 && IGNORED_WORKSPACE_DIRS.contains(segment.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        String fileName = parts[parts.length - 1];
        if ("AGENTS.md".equalsIgnoreCase(fileName) || "MEMORY.md".equalsIgnoreCase(fileName)) {
            return false;
        }
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return false;
        }
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return FALLBACK_DELIVERABLE_EXTENSIONS.contains(ext);
    }

    private List<FileEntry> listRegularFiles(Path dir) {
        if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) {
            return List.of();
        }
        Path normalized = dir.toAbsolutePath().normalize();
        List<FileEntry> entries = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(normalized)) {
            walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p))
                    .sorted(Comparator.comparing(p -> normalized.relativize(p).toString()))
                    .forEach(p -> {
                        if (hasSymlinkBetween(normalized, p)) {
                            return;
                        }
                        try {
                            String rel = normalized.relativize(p).toString().replace('\\', '/');
                            entries.add(new FileEntry(rel, Files.size(p)));
                        } catch (IOException ignored) {
                            // Ignore transient files
                        }
                    });
        } catch (IOException ignored) {
            return List.of();
        }
        return entries;
    }

    private static boolean needsCopy(Path srcFile, Path dstFile, long srcSize) throws IOException {
        if (!Files.isRegularFile(dstFile)) {
            return true;
        }
        long dstSize = Files.size(dstFile);
        if (dstSize != srcSize) {
            return true;
        }
        long srcMtime = Files.getLastModifiedTime(srcFile).toMillis();
        long dstMtime = Files.getLastModifiedTime(dstFile).toMillis();
        return srcMtime > dstMtime;
    }

    private static String fileSignature(Path file, long size) throws IOException {
        return size + ":" + Files.getLastModifiedTime(file).toMillis();
    }

    private static boolean hasSymlinkBetween(Path baseDir, Path target) {
        Path current = target;
        while (current != null && !current.equals(baseDir)) {
            if (Files.isSymbolicLink(current)) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private String trySanitizeThreadId(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return null;
        }
        try {
            return fileStore.sanitizeThreadId(threadId);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private ReentrantLock lockFor(String employeeId, String threadSegment) {
        String key = (employeeId == null ? "" : employeeId) + "::" + threadSegment;
        return syncLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
    }

    private record FileEntry(String relativePath, long sizeBytes) {}
}
