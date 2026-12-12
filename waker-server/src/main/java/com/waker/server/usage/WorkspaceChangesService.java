package com.waker.server.usage;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.workspace.ThreadWorkspaceAccessService;
import com.waker.server.workspace.WorkspaceFileStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/**
 * Scans a thread's workspace directories ({@code outputs/} and {@code uploads/}) safely to produce
 * structured file change lists and unified text diffs while rejecting symlink escapes, sensitive files,
 * and oversized/binary payloads.
 */
@Service
public final class WorkspaceChangesService {

    static final long MAX_DIFF_FILE_BYTES = 256L * 1024L;
    private static final int MAX_LCS_LINES = 400;
    private static final int MAX_PREVIEW_LINES = 250;
    private static final int DIFF_CONTEXT_LINES = 3;
    private static final int MAX_BASELINE_ENTRIES = 512;

    private static final Set<String> SENSITIVE_FILENAMES = Set.of(
            ".env",
            ".npmrc",
            ".netrc",
            ".pypirc",
            "id_rsa",
            "id_ed25519",
            "id_dsa",
            "credentials",
            "credentials.json",
            "secrets.json",
            "secrets.yaml",
            "secrets.yml");

    private static final Set<String> SENSITIVE_EXTENSIONS =
            Set.of("pem", "key", "p12", "pfx", "jks", "keystore", "secret");

    private static final Set<String> SENSITIVE_DIR_SEGMENTS = Set.of(".git", ".ssh", ".aws", ".gnupg");

    private final ThreadWorkspaceAccessService threadAccess;
    private final WorkspaceFileStore fileStore;
    private final ConcurrentHashMap<String, String> textBaselines = new ConcurrentHashMap<>();

    public WorkspaceChangesService(ThreadWorkspaceAccessService threadAccess, WorkspaceFileStore fileStore) {
        this.threadAccess = Objects.requireNonNull(threadAccess, "threadAccess must not be null");
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
    }

    /**
     * Captures the initial content of a text artifact before its first in-place overwrite so subsequent
     * diff queries can present accurate line-level additions and deletions.
     */
    public void captureBaselineIfAbsent(String threadId, String virtualPath, byte[] existingBytes) {
        if (threadId == null
                || threadId.isBlank()
                || virtualPath == null
                || virtualPath.isBlank()
                || existingBytes == null
                || existingBytes.length > MAX_DIFF_FILE_BYTES) {
            return;
        }
        String normalizedPath = normalizeVirtualPath(virtualPath);
        if (isSensitivePath(normalizedPath) || !fileStore.isConvertibleToMarkdown(normalizedPath, existingBytes)) {
            return;
        }
        if (textBaselines.size() >= MAX_BASELINE_ENTRIES) {
            textBaselines.clear();
        }
        textBaselines.putIfAbsent(threadId + "::" + normalizedPath, new String(existingBytes, StandardCharsets.UTF_8));
    }

    public Map<String, Object> scanThreadChanges(String threadId, String userId) {
        String validThreadId = threadAccess.validateThreadId(threadId);
        threadAccess.checkReadableIfExists(validThreadId, userId);

        Path outputsDir = fileStore.threadArtifactsDir(validThreadId);
        Path uploadsDir = fileStore.threadUploadsDir(validThreadId);

        List<Map<String, Object>> changes = new ArrayList<>();
        ScanCounters counters = new ScanCounters();

        scanDirectory(validThreadId, "outputs", "output", outputsDir, uploadsDir, changes, counters);
        scanDirectory(validThreadId, "uploads", "upload", uploadsDir, null, changes, counters);

        changes.sort(Comparator.comparing((Map<String, Object> m) -> {
                    String cat = String.valueOf(m.get("category"));
                    return "output".equals(cat) ? 0 : 1;
                })
                .thenComparing(m -> String.valueOf(m.get("path"))));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_files", changes.size());
        summary.put("added", counters.added);
        summary.put("modified", counters.modified);
        summary.put("uploaded", counters.uploaded);
        summary.put("additions", counters.totalAdditions);
        summary.put("deletions", counters.totalDeletions);
        summary.put("ignored_sensitive", counters.ignoredSensitive);
        summary.put("ignored_large", counters.ignoredLarge);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("thread_id", validThreadId);
        response.put("summary", summary);
        response.put("changes", changes);
        return response;
    }

    private void scanDirectory(
            String threadId,
            String prefix,
            String category,
            Path dir,
            Path uploadsBaselineDir,
            List<Map<String, Object>> out,
            ScanCounters counters) {
        if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) {
            return;
        }
        Path normalizedBase = dir.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(normalizedBase)) {
            List<Path> candidates = walk.filter(p -> !p.equals(normalizedBase))
                    .sorted(Comparator.comparing(
                            p -> normalizedBase.relativize(p).toString()))
                    .toList();
            for (Path candidate : candidates) {
                if (!Files.isRegularFile(candidate)
                        || Files.isSymbolicLink(candidate)
                        || hasSymlinkAncestor(normalizedBase, candidate)) {
                    continue;
                }
                String rel = normalizedBase.relativize(candidate).toString().replace('\\', '/');
                String fullVirtualPath = prefix + "/" + rel;

                // Validate strictly via WorkspaceFileStore to guarantee path traversal / symlink safety
                try {
                    fileStore.resolveUnderDir(normalizedBase, rel);
                } catch (WakerException ex) {
                    continue;
                }

                if (isSensitivePath(fullVirtualPath)) {
                    counters.ignoredSensitive++;
                    continue;
                }

                long size;
                Instant lastModified;
                try {
                    size = Files.size(candidate);
                    lastModified = Files.getLastModifiedTime(candidate).toInstant();
                } catch (IOException ignored) {
                    continue;
                }

                String filename = candidate.getFileName().toString();
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", fullVirtualPath);
                entry.put("filename", filename);
                entry.put("category", category);
                entry.put("size", size);
                entry.put("updated_at", lastModified.toString());

                if (size > MAX_DIFF_FILE_BYTES) {
                    counters.ignoredLarge++;
                    String status = "upload".equals(category) ? "uploaded" : "added";
                    incrementStatusCounter(counters, status);
                    entry.put("status", status);
                    entry.put("mime_type", fileStore.detectMimeType(filename, new byte[0]));
                    entry.put("sha256", "");
                    entry.put("binary", false);
                    entry.put("truncated", true);
                    entry.put("skipped_reason", "file_too_large");
                    entry.put("additions", 0);
                    entry.put("deletions", 0);
                    entry.put("summary", "文件体积超过 256 KB，已跳过正文 Diff 对比");
                    entry.put("diff", "");
                    out.add(entry);
                    continue;
                }

                byte[] bytes;
                try {
                    bytes = Files.readAllBytes(candidate);
                } catch (IOException ignored) {
                    continue;
                }

                String mimeType = fileStore.detectMimeType(filename, bytes);
                String sha256 = fileStore.sha256Hex(bytes);
                boolean isText = fileStore.isConvertibleToMarkdown(filename, bytes)
                        && !mimeType.startsWith("image/")
                        && !"application/pdf".equals(mimeType)
                        && !"application/zip".equals(mimeType);

                entry.put("mime_type", mimeType);
                entry.put("sha256", sha256);
                entry.put("binary", !isText);

                if (!isText) {
                    String status = "upload".equals(category) ? "uploaded" : "added";
                    incrementStatusCounter(counters, status);
                    entry.put("status", status);
                    entry.put("truncated", false);
                    entry.put("additions", 0);
                    entry.put("deletions", 0);
                    entry.put("summary", "二进制文件（" + mimeType + "），暂不展示行级文本 Diff");
                    entry.put("diff", "");
                    out.add(entry);
                    continue;
                }

                String currentText = new String(bytes, StandardCharsets.UTF_8);
                String baselineText = resolveBaselineText(threadId, fullVirtualPath, rel, uploadsBaselineDir);

                if (baselineText != null) {
                    DiffResult diffResult = buildUnifiedDiff(fullVirtualPath, baselineText, currentText);
                    String status =
                            diffResult.additions() == 0 && diffResult.deletions() == 0 ? "unchanged" : "modified";
                    if ("modified".equals(status)) {
                        counters.modified++;
                    } else {
                        counters.added++;
                    }
                    counters.totalAdditions += diffResult.additions();
                    counters.totalDeletions += diffResult.deletions();
                    entry.put("status", status);
                    entry.put("truncated", diffResult.truncated());
                    entry.put("additions", diffResult.additions());
                    entry.put("deletions", diffResult.deletions());
                    entry.put(
                            "summary",
                            "modified".equals(status)
                                    ? "新增 " + diffResult.additions() + " 行，删除 " + diffResult.deletions() + " 行"
                                    : "文件内容与基线一致");
                    entry.put("diff", diffResult.diffText());
                } else {
                    String status = "upload".equals(category) ? "uploaded" : "added";
                    incrementStatusCounter(counters, status);
                    DiffResult addedDiff = buildAddedFileDiff(fullVirtualPath, currentText);
                    counters.totalAdditions += addedDiff.additions();
                    entry.put("status", status);
                    entry.put("truncated", addedDiff.truncated());
                    entry.put("additions", addedDiff.additions());
                    entry.put("deletions", 0);
                    entry.put(
                            "summary",
                            ("upload".equals(category) ? "上传文本文件，共 " : "新增文件，共 ") + addedDiff.additions() + " 行");
                    entry.put("diff", addedDiff.diffText());
                }

                out.add(entry);
            }
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to scan thread workspace changes", ex);
        }
    }

    private String resolveBaselineText(String threadId, String fullVirtualPath, String rel, Path uploadsBaselineDir) {
        String captured = textBaselines.get(threadId + "::" + normalizeVirtualPath(fullVirtualPath));
        if (captured != null) {
            return captured;
        }
        if (uploadsBaselineDir != null && Files.isDirectory(uploadsBaselineDir)) {
            try {
                Path uploadMatch = fileStore.resolveUnderDir(uploadsBaselineDir, rel);
                if (Files.isRegularFile(uploadMatch)
                        && !Files.isSymbolicLink(uploadMatch)
                        && Files.size(uploadMatch) <= MAX_DIFF_FILE_BYTES) {
                    byte[] uploadBytes = Files.readAllBytes(uploadMatch);
                    if (fileStore.isConvertibleToMarkdown(rel, uploadBytes)) {
                        return new String(uploadBytes, StandardCharsets.UTF_8);
                    }
                }
            } catch (Exception ignored) {
                // No readable upload baseline
            }
        }
        return null;
    }

    static boolean isSensitivePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String normalized = rawPath.replace('\\', '/').toLowerCase(Locale.ROOT);
        String[] segments = normalized.split("/");
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i].trim();
            if (seg.isEmpty()) {
                continue;
            }
            if (SENSITIVE_DIR_SEGMENTS.contains(seg)) {
                return true;
            }
            if (i == segments.length - 1) {
                if (SENSITIVE_FILENAMES.contains(seg)
                        || seg.startsWith(".env.")
                        || seg.endsWith(".env")
                        || seg.contains("secret")
                        || seg.contains("credential")) {
                    return true;
                }
                int dot = seg.lastIndexOf('.');
                if (dot >= 0 && dot < seg.length() - 1) {
                    String ext = seg.substring(dot + 1);
                    if (SENSITIVE_EXTENSIONS.contains(ext)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static DiffResult buildAddedFileDiff(String path, String content) {
        List<String> lines = splitLines(content);
        int total = lines.size();
        boolean truncated = total > MAX_PREVIEW_LINES;
        int limit = Math.min(total, MAX_PREVIEW_LINES);

        StringBuilder sb = new StringBuilder();
        sb.append("--- /dev/null\n");
        sb.append("+++ b/").append(path).append("\n");
        sb.append("@@ -0,0 +1,").append(limit).append(" @@\n");
        for (int i = 0; i < limit; i++) {
            sb.append('+').append(lines.get(i)).append('\n');
        }
        if (truncated) {
            sb.append("... (已省略其余 ").append(total - limit).append(" 行)\n");
        }
        return new DiffResult(total, 0, truncated, sb.toString());
    }

    static DiffResult buildUnifiedDiff(String path, String oldContent, String newContent) {
        List<String> oldLines = splitLines(oldContent);
        List<String> newLines = splitLines(newContent);
        if (oldLines.equals(newLines)) {
            return new DiffResult(0, 0, false, "");
        }

        List<DiffOp> ops;
        boolean truncated = false;
        if (oldLines.size() <= MAX_LCS_LINES && newLines.size() <= MAX_LCS_LINES) {
            ops = computeLcsDiff(oldLines, newLines);
        } else {
            // Bounded prefix/suffix trimming fallback for larger files
            ops = computeSimpleBlockDiff(oldLines, newLines);
        }

        int additions = 0;
        int deletions = 0;
        for (DiffOp op : ops) {
            if (op.type() == '+') {
                additions++;
            } else if (op.type() == '-') {
                deletions++;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("--- a/").append(path).append("\n");
        sb.append("+++ b/").append(path).append("\n");

        int emittedLines = 0;
        int idx = 0;
        while (idx < ops.size()) {
            // Find next changed op
            int changeStart = idx;
            while (changeStart < ops.size() && ops.get(changeStart).type() == ' ') {
                changeStart++;
            }
            if (changeStart >= ops.size()) {
                break;
            }
            int hunkStart = Math.max(idx, changeStart - DIFF_CONTEXT_LINES);
            int hunkEnd = changeStart;
            int trailingEqual = 0;
            while (hunkEnd < ops.size()) {
                if (ops.get(hunkEnd).type() == ' ') {
                    trailingEqual++;
                    if (trailingEqual > DIFF_CONTEXT_LINES * 2) {
                        hunkEnd -= DIFF_CONTEXT_LINES;
                        break;
                    }
                } else {
                    trailingEqual = 0;
                }
                hunkEnd++;
            }
            if (hunkEnd > ops.size()) {
                hunkEnd = ops.size();
            }

            int oldStart = countOldLinesBefore(ops, hunkStart) + 1;
            int newStart = countNewLinesBefore(ops, hunkStart) + 1;
            int oldCount = 0;
            int newCount = 0;
            for (int k = hunkStart; k < hunkEnd; k++) {
                char t = ops.get(k).type();
                if (t == ' ' || t == '-') {
                    oldCount++;
                }
                if (t == ' ' || t == '+') {
                    newCount++;
                }
            }
            sb.append("@@ -")
                    .append(oldStart)
                    .append(',')
                    .append(oldCount)
                    .append(" +")
                    .append(newStart)
                    .append(',')
                    .append(newCount)
                    .append(" @@\n");

            for (int k = hunkStart; k < hunkEnd; k++) {
                if (emittedLines >= MAX_PREVIEW_LINES) {
                    truncated = true;
                    break;
                }
                DiffOp op = ops.get(k);
                sb.append(op.type()).append(op.line()).append('\n');
                emittedLines++;
            }
            if (truncated) {
                sb.append("... (Diff 预览已截断，仅展示前 ").append(MAX_PREVIEW_LINES).append(" 行)\n");
                break;
            }
            idx = hunkEnd;
        }

        return new DiffResult(additions, deletions, truncated, sb.toString());
    }

    private static List<DiffOp> computeLcsDiff(List<String> a, List<String> b) {
        int m = a.size();
        int n = b.size();
        int[][] dp = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                if (a.get(i).equals(b.get(j))) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }
        List<DiffOp> ops = new ArrayList<>(m + n);
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (a.get(i).equals(b.get(j))) {
                ops.add(new DiffOp(' ', a.get(i)));
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                ops.add(new DiffOp('-', a.get(i)));
                i++;
            } else {
                ops.add(new DiffOp('+', b.get(j)));
                j++;
            }
        }
        while (i < m) {
            ops.add(new DiffOp('-', a.get(i++)));
        }
        while (j < n) {
            ops.add(new DiffOp('+', b.get(j++)));
        }
        return ops;
    }

    private static List<DiffOp> computeSimpleBlockDiff(List<String> a, List<String> b) {
        int prefix = 0;
        int minLen = Math.min(a.size(), b.size());
        while (prefix < minLen && a.get(prefix).equals(b.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < (minLen - prefix) && a.get(a.size() - 1 - suffix).equals(b.get(b.size() - 1 - suffix))) {
            suffix++;
        }
        List<DiffOp> ops = new ArrayList<>();
        for (int i = 0; i < prefix; i++) {
            ops.add(new DiffOp(' ', a.get(i)));
        }
        for (int i = prefix; i < a.size() - suffix; i++) {
            ops.add(new DiffOp('-', a.get(i)));
        }
        for (int j = prefix; j < b.size() - suffix; j++) {
            ops.add(new DiffOp('+', b.get(j)));
        }
        for (int i = a.size() - suffix; i < a.size(); i++) {
            ops.add(new DiffOp(' ', a.get(i)));
        }
        return ops;
    }

    private static int countOldLinesBefore(List<DiffOp> ops, int endExclusive) {
        int count = 0;
        for (int i = 0; i < endExclusive; i++) {
            char t = ops.get(i).type();
            if (t == ' ' || t == '-') {
                count++;
            }
        }
        return count;
    }

    private static int countNewLinesBefore(List<DiffOp> ops, int endExclusive) {
        int count = 0;
        for (int i = 0; i < endExclusive; i++) {
            char t = ops.get(i).type();
            if (t == ' ' || t == '+') {
                count++;
            }
        }
        return count;
    }

    private static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.endsWith("\n")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            return List.of();
        }
        return List.of(normalized.split("\n", -1));
    }

    private static boolean hasSymlinkAncestor(Path baseDir, Path target) {
        Path current = target;
        while (current != null && !current.equals(baseDir)) {
            if (Files.isSymbolicLink(current)) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private static String normalizeVirtualPath(String rawPath) {
        String cleaned = rawPath.replace('\\', '/').replaceAll("^/+", "");
        if (cleaned.startsWith("mnt/user-data/")) {
            cleaned = cleaned.substring("mnt/user-data/".length());
        }
        if (!cleaned.startsWith("outputs/") && !cleaned.startsWith("uploads/")) {
            return "outputs/" + cleaned;
        }
        return cleaned;
    }

    private static void incrementStatusCounter(ScanCounters counters, String status) {
        if ("uploaded".equals(status)) {
            counters.uploaded++;
        } else if ("modified".equals(status)) {
            counters.modified++;
        } else {
            counters.added++;
        }
    }

    private record DiffOp(char type, String line) {}

    record DiffResult(int additions, int deletions, boolean truncated, String diffText) {}

    private static final class ScanCounters {
        int added;
        int modified;
        int uploaded;
        int totalAdditions;
        int totalDeletions;
        int ignoredSensitive;
        int ignoredLarge;
    }
}
