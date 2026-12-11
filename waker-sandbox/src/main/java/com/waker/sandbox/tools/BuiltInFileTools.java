package com.waker.sandbox.tools;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.sandbox.FileOperationLock;
import com.waker.sandbox.SafePathValidator;
import com.waker.sandbox.Sandbox;
import com.waker.sandbox.SandboxClientLease;
import com.waker.sandbox.SandboxManager;
import com.waker.sandbox.SandboxProperties;
import com.waker.sandbox.Utf8ByteTruncator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Built-in workspace file tools: read_file, write_file, edit_file, list_dir, grep_search (and glob).
 * Enforces path traversal & symlink checks, per-file size limits, workspace isolation,
 * virtual-thread-safe {@link FileOperationLock} protection, and {@link WorkspaceChangeTracker} auditing.
 */
public final class BuiltInFileTools {

    public static final int DEFAULT_READ_LIMIT_LINES = 500;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 128 * 1024;
    public static final int DEFAULT_MAX_FILE_BYTES = SandboxProperties.DEFAULT_MAX_FILE_BYTES;
    public static final int DEFAULT_MAX_GREP_MATCHES = 200;
    public static final int DEFAULT_MAX_LIST_ENTRIES = 500;
    private static final int MAX_GREP_LINE_CHARS = 512;

    @FunctionalInterface
    private interface SandboxExecutor {
        <T> T execute(Function<Sandbox, T> action);
    }

    private final SandboxExecutor executor;
    private final FileOperationLock fileLock;
    private final WorkspaceChangeTracker changeTracker;
    private final int maxFileBytes;
    private final int maxOutputBytes;

    public BuiltInFileTools(Sandbox sandbox, FileOperationLock fileLock, WorkspaceChangeTracker changeTracker) {
        this(sandbox, fileLock, changeTracker, DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_OUTPUT_BYTES);
    }

    public BuiltInFileTools(
            Sandbox sandbox,
            FileOperationLock fileLock,
            WorkspaceChangeTracker changeTracker,
            int maxFileBytes,
            int maxOutputBytes) {
        Objects.requireNonNull(sandbox, "sandbox must not be null");
        this.executor = new SandboxExecutor() {
            @Override
            public <T> T execute(Function<Sandbox, T> action) {
                return action.apply(sandbox);
            }
        };
        this.fileLock = Objects.requireNonNull(fileLock, "fileLock must not be null");
        this.changeTracker = Objects.requireNonNull(changeTracker, "changeTracker must not be null");
        this.maxFileBytes = validatePositiveLimit(maxFileBytes, "maxFileBytes");
        this.maxOutputBytes = validatePositiveLimit(maxOutputBytes, "maxOutputBytes");
    }

    public BuiltInFileTools(SandboxManager sandboxManager, String workspaceId, WorkspaceChangeTracker changeTracker) {
        Objects.requireNonNull(sandboxManager, "sandboxManager must not be null");
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "workspaceId must not be blank");
        }
        String trimmedId = workspaceId.trim();
        this.executor = new SandboxExecutor() {
            @Override
            public <T> T execute(Function<Sandbox, T> action) {
                try (SandboxClientLease lease = sandboxManager.acquire(trimmedId)) {
                    return action.apply(lease.sandbox());
                }
            }
        };
        this.fileLock = sandboxManager.fileOperationLock();
        this.changeTracker = Objects.requireNonNull(changeTracker, "changeTracker must not be null");
        this.maxFileBytes = sandboxManager.properties().maxFileBytes();
        this.maxOutputBytes = Math.min(sandboxManager.properties().maxOutputBytes(), DEFAULT_MAX_OUTPUT_BYTES);
    }

    public record DirectoryEntry(String name, String path, boolean directory, long sizeBytes) {}

    public record GrepMatch(String path, int lineNumber, String line) {}

    public List<DirectoryEntry> listDir(String relativePath) {
        String targetPath = (relativePath == null || relativePath.isBlank()) ? "." : relativePath;
        return executor.execute(sandbox -> {
            Path dir = sandbox.resolvePath(targetPath);
            if (!Files.exists(dir)) {
                throw new WakerException(ErrorCode.NOT_FOUND, "Directory not found: " + targetPath);
            }
            if (!Files.isDirectory(dir)) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Path is not a directory: " + targetPath);
            }
            try (Stream<Path> children = Files.list(dir)) {
                return children.filter(child -> SafePathValidator.isWithinRealRoot(sandbox.workspaceDir(), child))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .limit(DEFAULT_MAX_LIST_ENTRIES)
                        .map(child -> toEntry(sandbox.workspaceDir(), child))
                        .toList();
            } catch (IOException ex) {
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to list directory", ex);
            }
        });
    }

    public List<DirectoryEntry> ls(String relativePath) {
        return listDir(relativePath);
    }

    public String readFile(String relativePath, Integer offsetLine, Integer limitLines) {
        return executor.execute(sandbox -> {
            Path file = sandbox.resolvePath(relativePath);
            return fileLock.withLock(file, () -> {
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.exists(file)) {
                    throw new WakerException(ErrorCode.NOT_FOUND, "File not found: " + relativePath);
                }
                if (Files.isDirectory(file)) {
                    throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Path is a directory: " + relativePath);
                }
                if (!SafePathValidator.isWithinRealRoot(sandbox.workspaceDir(), file)) {
                    throw new WakerException(
                            ErrorCode.PATH_TRAVERSAL_DENIED, "Path escapes workspace: " + relativePath);
                }
                try {
                    long size = Files.size(file);
                    if (size > maxFileBytes) {
                        throw new WakerException(
                                ErrorCode.INVALID_ARGUMENT,
                                "File size " + size + " bytes exceeds maximum allowed " + maxFileBytes + " bytes");
                    }
                    byte[] raw = Files.readAllBytes(file);
                    if (containsNullByte(raw)) {
                        throw new WakerException(
                                ErrorCode.INVALID_ARGUMENT, "Binary file cannot be read as text: " + relativePath);
                    }
                    String decoded = new String(raw, StandardCharsets.UTF_8);
                    List<String> lines = decoded.lines().toList();
                    int start = (offsetLine == null || offsetLine < 1) ? 1 : offsetLine;
                    int limit = (limitLines == null || limitLines <= 0) ? DEFAULT_READ_LIMIT_LINES : limitLines;
                    if (start > lines.size()) {
                        return "";
                    }
                    int end = Math.min(lines.size(), start - 1 + limit);
                    StringBuilder sb = new StringBuilder();
                    for (int i = start - 1; i < end; i++) {
                        sb.append(i + 1).append(": ").append(lines.get(i));
                        if (i + 1 < end) {
                            sb.append('\n');
                        }
                    }
                    return Utf8ByteTruncator.truncate(sb.toString(), maxOutputBytes)
                            .text();
                } catch (WakerException ex) {
                    throw ex;
                } catch (IOException ex) {
                    throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to read file", ex);
                }
            });
        });
    }

    public String writeFile(String relativePath, String content) {
        String body = content == null ? "" : content;
        byte[] encoded = body.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > maxFileBytes) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Content size " + encoded.length + " bytes exceeds maximum allowed " + maxFileBytes + " bytes");
        }
        return executor.execute(sandbox -> {
            Path file = sandbox.resolvePath(relativePath);
            return fileLock.withLock(file, () -> {
                if (Files.isDirectory(file)) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT, "Target path is an existing directory: " + relativePath);
                }
                try {
                    boolean existed = Files.exists(file);
                    Path parent = file.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    // Re-verify resolved path after creating parent directories to defend against TOCTOU symlink races.
                    Path verified = sandbox.resolvePath(relativePath);
                    Files.write(verified, encoded);
                    String rel = normalizeRelative(sandbox.workspaceDir(), verified);
                    changeTracker.record(
                            sandbox.workspaceId(),
                            rel,
                            existed
                                    ? WorkspaceChangeTracker.ChangeType.MODIFIED
                                    : WorkspaceChangeTracker.ChangeType.CREATED);
                    return "Wrote " + encoded.length + " bytes to " + rel;
                } catch (WakerException ex) {
                    throw ex;
                } catch (IOException ex) {
                    throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to write file", ex);
                }
            });
        });
    }

    public String editFile(String relativePath, String oldStr, String newStr, boolean replaceAll) {
        if (oldStr == null || oldStr.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "old_str must not be empty");
        }
        String replacement = newStr == null ? "" : newStr;
        return executor.execute(sandbox -> {
            Path file = sandbox.resolvePath(relativePath);
            return fileLock.withLock(file, () -> {
                if (!Files.exists(file) || Files.isDirectory(file)) {
                    throw new WakerException(ErrorCode.NOT_FOUND, "File not found: " + relativePath);
                }
                try {
                    long existingSize = Files.size(file);
                    if (existingSize > maxFileBytes) {
                        throw new WakerException(
                                ErrorCode.INVALID_ARGUMENT,
                                "File size " + existingSize + " bytes exceeds maximum allowed " + maxFileBytes
                                        + " bytes");
                    }
                    byte[] raw = Files.readAllBytes(file);
                    if (containsNullByte(raw)) {
                        throw new WakerException(
                                ErrorCode.INVALID_ARGUMENT, "Binary file cannot be edited as text: " + relativePath);
                    }
                    String original = new String(raw, StandardCharsets.UTF_8);
                    int firstIdx = original.indexOf(oldStr);
                    if (firstIdx < 0) {
                        throw new WakerException(ErrorCode.INVALID_ARGUMENT, "old_str not found in file");
                    }
                    String updated;
                    int count;
                    if (replaceAll) {
                        count = countOccurrences(original, oldStr);
                        updated = original.replace(oldStr, replacement);
                    } else {
                        if (original.indexOf(oldStr, firstIdx + oldStr.length()) >= 0) {
                            throw new WakerException(
                                    ErrorCode.CONFLICT,
                                    "old_str matched multiple locations; provide more context or set replaceAll=true");
                        }
                        count = 1;
                        updated = original.substring(0, firstIdx)
                                + replacement
                                + original.substring(firstIdx + oldStr.length());
                    }
                    byte[] updatedBytes = updated.getBytes(StandardCharsets.UTF_8);
                    if (updatedBytes.length > maxFileBytes) {
                        throw new WakerException(
                                ErrorCode.INVALID_ARGUMENT,
                                "Updated file size " + updatedBytes.length + " bytes exceeds maximum allowed "
                                        + maxFileBytes + " bytes");
                    }
                    Files.write(file, updatedBytes);
                    String rel = normalizeRelative(sandbox.workspaceDir(), file);
                    changeTracker.record(sandbox.workspaceId(), rel, WorkspaceChangeTracker.ChangeType.MODIFIED);
                    return "Replaced " + count + " occurrence(s) in " + rel;
                } catch (WakerException ex) {
                    throw ex;
                } catch (IOException ex) {
                    throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to update file", ex);
                }
            });
        });
    }

    public String strReplace(String relativePath, String oldStr, String newStr, boolean replaceAll) {
        return editFile(relativePath, oldStr, newStr, replaceAll);
    }

    public List<String> glob(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Glob pattern must not be blank");
        }
        PathMatcher matcher;
        try {
            matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid glob pattern: " + pattern, ex);
        }

        return executor.execute(sandbox -> {
            Path root = sandbox.workspaceDir();
            try (Stream<Path> walk = Files.walk(root)) {
                return walk.filter(path -> !Files.isSymbolicLink(path))
                        .filter(Files::isRegularFile)
                        .filter(path -> SafePathValidator.isWithinRealRoot(root, path))
                        .map(root::relativize)
                        .filter(rel -> matcher.matches(rel) || matcher.matches(rel.getFileName()))
                        .map(rel -> rel.toString().replace('\\', '/'))
                        .sorted()
                        .toList();
            } catch (IOException ex) {
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to run glob search", ex);
            }
        });
    }

    public List<GrepMatch> grepSearch(String regex, String relativePath, Integer maxMatches) {
        if (regex == null || regex.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Grep regex must not be blank");
        }
        Pattern compiled;
        try {
            compiled = Pattern.compile(regex);
        } catch (PatternSyntaxException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid regex: " + ex.getDescription(), ex);
        }

        String targetPath = (relativePath == null || relativePath.isBlank()) ? "." : relativePath;
        int limit = (maxMatches == null || maxMatches <= 0)
                ? DEFAULT_MAX_GREP_MATCHES
                : Math.min(maxMatches, DEFAULT_MAX_GREP_MATCHES);

        return executor.execute(sandbox -> {
            Path searchRoot = sandbox.resolvePath(targetPath);
            if (!Files.exists(searchRoot)) {
                throw new WakerException(ErrorCode.NOT_FOUND, "Search path not found: " + targetPath);
            }

            Path root = sandbox.workspaceDir();
            List<GrepMatch> matches = new ArrayList<>();
            try (Stream<Path> walk = Files.isDirectory(searchRoot) ? Files.walk(searchRoot) : Stream.of(searchRoot)) {
                List<Path> files = walk.filter(path -> !Files.isSymbolicLink(path))
                        .filter(Files::isRegularFile)
                        .filter(path -> SafePathValidator.isWithinRealRoot(root, path))
                        .sorted()
                        .toList();
                for (Path file : files) {
                    if (matches.size() >= limit) {
                        break;
                    }
                    if (!isSearchableTextFile(file)) {
                        continue;
                    }
                    List<String> lines;
                    try {
                        byte[] raw = Files.readAllBytes(file);
                        if (containsNullByte(raw)) {
                            continue;
                        }
                        lines = new String(raw, StandardCharsets.UTF_8).lines().toList();
                    } catch (IOException ignored) {
                        continue;
                    }
                    String rel = normalizeRelative(root, file);
                    for (int i = 0; i < lines.size() && matches.size() < limit; i++) {
                        String line = lines.get(i);
                        Matcher m = compiled.matcher(line);
                        if (m.find()) {
                            String clipped = line.length() > MAX_GREP_LINE_CHARS
                                    ? line.substring(0, MAX_GREP_LINE_CHARS) + "..."
                                    : line;
                            matches.add(new GrepMatch(rel, i + 1, clipped));
                        }
                    }
                }
            } catch (IOException ex) {
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to run grep", ex);
            }
            return matches;
        });
    }

    public List<GrepMatch> grep(String regex, String relativePath, Integer maxMatches) {
        return grepSearch(regex, relativePath, maxMatches);
    }

    private boolean isSearchableTextFile(Path file) {
        try {
            return Files.size(file) <= maxFileBytes;
        } catch (IOException ex) {
            return false;
        }
    }

    private static DirectoryEntry toEntry(Path workspaceDir, Path path) {
        boolean isDir = Files.isDirectory(path);
        long size = 0L;
        if (!isDir) {
            try {
                size = Files.size(path);
            } catch (IOException ignored) {
                size = 0L;
            }
        }
        return new DirectoryEntry(path.getFileName().toString(), normalizeRelative(workspaceDir, path), isDir, size);
    }

    private static String normalizeRelative(Path workspaceDir, Path path) {
        return workspaceDir
                .toAbsolutePath()
                .normalize()
                .relativize(path.toAbsolutePath().normalize())
                .toString()
                .replace('\\', '/');
    }

    private static boolean containsNullByte(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static int validatePositiveLimit(int value, String name) {
        if (value <= 0) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, name + " must be positive");
        }
        return value;
    }
}
