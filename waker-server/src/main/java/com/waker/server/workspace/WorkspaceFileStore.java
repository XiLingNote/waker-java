package com.waker.server.workspace;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Safe local filesystem helper for project shelves, thread uploads, and thread artifacts
 * with strict path traversal and symlink escape protection.
 */
@Component
public final class WorkspaceFileStore {

    private static final Pattern SAFE_SEGMENT = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Pattern SAFE_THREAD_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "txt",
            "md",
            "markdown",
            "json",
            "yaml",
            "yml",
            "xml",
            "csv",
            "tsv",
            "html",
            "htm",
            "css",
            "js",
            "ts",
            "jsx",
            "tsx",
            "java",
            "py",
            "go",
            "rs",
            "sh",
            "sql",
            "log",
            "ini",
            "toml",
            "properties");
    private static final Set<String> ACTIVE_CONTENT_MIMES =
            Set.of("text/html", "application/xhtml+xml", "image/svg+xml", "application/javascript", "text/javascript");

    private final Path rootDir;

    public WorkspaceFileStore(WorkspaceStorageProperties properties) {
        WorkspaceStorageProperties effective = properties == null ? WorkspaceStorageProperties.defaults() : properties;
        this.rootDir = Path.of(effective.dataDir()).toAbsolutePath().normalize();
    }

    public Path rootDir() {
        return rootDir;
    }

    public Path projectObjectsDir(String userId) {
        return resolveUnderRoot("users", sanitizeSegment(userId, "userId"), "project-objects");
    }

    public Path threadUploadsDir(String threadId) {
        return resolveUnderRoot("threads", threadDirSegment(threadId), "uploads");
    }

    public Path threadArtifactsDir(String threadId) {
        return resolveUnderRoot("threads", threadDirSegment(threadId), "outputs");
    }

    /**
     * Validates a thread/session identifier (allowing Waker namespace prefixes such as
     * {@code proactive:<projectId>:<eventId>} up to 128 chars while strictly rejecting traversal characters).
     */
    public String sanitizeThreadId(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid threadId");
        }
        String trimmed = threadId.trim();
        if (!SAFE_THREAD_ID.matcher(trimmed).matches()
                || trimmed.contains("..")
                || trimmed.contains("::")
                || trimmed.endsWith(":")) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid threadId");
        }
        return trimmed;
    }

    /**
     * Maps a validated {@code threadId} to a portable single-segment filesystem directory name.
     * Standard safe IDs without colons (<= 64 chars) are preserved verbatim; namespaced or long IDs are
     * deterministically hashed so Windows/Linux filesystems and path length limits remain safe.
     */
    public String threadDirSegment(String threadId) {
        String valid = sanitizeThreadId(threadId);
        if (SAFE_SEGMENT.matcher(valid).matches() && valid.length() <= 64) {
            return valid;
        }
        String safePrefix = valid.replace(':', '_').replaceAll("[^A-Za-z0-9._-]", "_");
        if (safePrefix.length() > 32) {
            safePrefix = safePrefix.substring(0, 32);
        }
        String digest = sha256Hex(valid.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        return safePrefix + "__" + digest;
    }

    public Path resolveRelativeSafe(String relativePath) {
        return resolveUnderDir(rootDir, relativePath);
    }

    public Path resolveUnderDir(Path baseDir, String relativePath) {
        Objects.requireNonNull(baseDir, "baseDir must not be null");
        if (relativePath == null || relativePath.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Path must not be blank");
        }
        String raw = relativePath.trim();
        if (raw.indexOf('\0') >= 0
                || raw.startsWith("/")
                || raw.startsWith("\\")
                || (raw.length() >= 2 && Character.isLetter(raw.charAt(0)) && raw.charAt(1) == ':')) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Absolute or invalid path rejected: " + relativePath);
        }

        String cleaned = raw.replace('\\', '/');
        String[] segments = cleaned.split("/");
        for (String segment : segments) {
            if ("..".equals(segment)) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED, "Path traversal segment '..' rejected: " + relativePath);
            }
        }

        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        Path resolved = normalizedBase.resolve(cleaned).normalize();
        if (!resolved.startsWith(normalizedBase) || resolved.equals(normalizedBase)) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Path traversal rejected");
        }
        validateNoSymlinkEscape(normalizedBase, resolved, relativePath);
        return resolved;
    }

    public String toRelativePath(Path absolutePath) {
        Path normalized = absolutePath.toAbsolutePath().normalize();
        if (!normalized.startsWith(rootDir)) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Path outside workspace root");
        }
        return rootDir.relativize(normalized).toString().replace('\\', '/');
    }

    public void ensureDirectory(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to create workspace directory", ex);
        }
    }

    public String normalizeFilename(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return "unnamed.bin";
        }
        String stripped = rawName.replace('\\', '/');
        int slashIdx = stripped.lastIndexOf('/');
        String base = slashIdx >= 0 ? stripped.substring(slashIdx + 1) : stripped;
        base = base.replaceAll("[\\p{Cntrl}]", "").trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return "unnamed.bin";
        }
        if (base.length() > 200) {
            base = base.substring(0, 200);
        }
        return base;
    }

    public String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes must not be null");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public String detectMimeType(String filename, byte[] sampleBytes) {
        String ext = extensionOf(filename);
        return switch (ext) {
            case "md", "markdown" -> "text/markdown";
            case "txt", "log" -> "text/plain";
            case "json" -> "application/json";
            case "yaml", "yml" -> "application/x-yaml";
            case "csv" -> "text/csv";
            case "tsv" -> "text/tab-separated-values";
            case "html", "htm" -> "text/html";
            case "css" -> "text/css";
            case "js" -> "application/javascript";
            case "xml" -> "application/xml";
            case "pdf" -> "application/pdf";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "svg" -> "image/svg+xml";
            case "zip" -> "application/zip";
            default -> isLikelyUtf8Text(sampleBytes) ? "text/plain" : "application/octet-stream";
        };
    }

    public boolean isActiveContentMime(String mimeType) {
        if (mimeType == null) {
            return false;
        }
        String base = stripMimeParams(mimeType).toLowerCase(Locale.ROOT);
        return ACTIVE_CONTENT_MIMES.contains(base);
    }

    public static org.springframework.http.MediaType resolveResponseMediaType(String rawMimeType) {
        String effective =
                (rawMimeType == null || rawMimeType.isBlank()) ? "application/octet-stream" : rawMimeType.trim();
        org.springframework.http.MediaType parsed = org.springframework.http.MediaType.parseMediaType(effective);
        if (parsed.getCharset() != null) {
            return parsed;
        }
        if (isUtf8TextMediaType(parsed)) {
            return new org.springframework.http.MediaType(parsed, StandardCharsets.UTF_8);
        }
        return parsed;
    }

    private static boolean isUtf8TextMediaType(org.springframework.http.MediaType mediaType) {
        String type = mediaType.getType().toLowerCase(Locale.ROOT);
        String subtype = mediaType.getSubtype().toLowerCase(Locale.ROOT);
        if ("text".equals(type)) {
            return true;
        }
        if ("application".equals(type)) {
            return "json".equals(subtype)
                    || "xml".equals(subtype)
                    || "javascript".equals(subtype)
                    || "x-javascript".equals(subtype)
                    || "x-yaml".equals(subtype)
                    || "yaml".equals(subtype)
                    || subtype.endsWith("+json")
                    || subtype.endsWith("+xml");
        }
        return "image".equals(type) && "svg+xml".equals(subtype);
    }

    private static String stripMimeParams(String mimeType) {
        int semi = mimeType.indexOf(';');
        return (semi >= 0 ? mimeType.substring(0, semi) : mimeType).trim();
    }

    public boolean isConvertibleToMarkdown(String filename, byte[] bytes) {
        String ext = extensionOf(filename);
        return TEXT_EXTENSIONS.contains(ext) || isLikelyUtf8Text(bytes);
    }

    public String convertToMarkdown(String filename, byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        String ext = extensionOf(filename);
        if ("md".equals(ext) || "markdown".equals(ext) || "txt".equals(ext)) {
            return text;
        }
        if ("html".equals(ext) || "htm".equals(ext)) {
            String stripped = text.replaceAll("(?is)<script.*?</script>", "")
                    .replaceAll("(?is)<style.*?</style>", "")
                    .replaceAll("(?s)<[^>]+>", " ")
                    .replaceAll("[ \\t]+", " ")
                    .replaceAll("\\n{3,}", "\n\n")
                    .trim();
            return "# " + filename + "\n\n" + stripped + "\n";
        }
        return "# " + filename + "\n\n```" + ext + "\n" + text + "\n```\n";
    }

    public String extensionOf(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        return filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public String sanitizeSegment(String value, String fieldName) {
        if (value == null || value.isBlank() || !SAFE_SEGMENT.matcher(value).matches() || value.contains("..")) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid " + fieldName);
        }
        return value;
    }

    private void validateNoSymlinkEscape(Path normalizedBase, Path resolved, String rawInput) {
        if (Files.isSymbolicLink(resolved) || hasSymlinkAncestor(normalizedBase, resolved)) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Symbolic link escape rejected: " + rawInput);
        }
        if (!Files.exists(normalizedBase)) {
            return;
        }
        try {
            Path realBase = normalizedBase.toRealPath();
            Path existingAncestor = findClosestExistingAncestor(resolved, normalizedBase);
            if (existingAncestor != null) {
                Path realAncestor = existingAncestor.toRealPath();
                if (!realAncestor.startsWith(realBase)) {
                    throw new WakerException(
                            ErrorCode.PATH_TRAVERSAL_DENIED,
                            "Resolved real path escapes workspace directory: " + rawInput);
                }
            }
        } catch (WakerException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Failed to verify real path: " + rawInput, ex);
        }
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

    private static Path findClosestExistingAncestor(Path target, Path stopAt) {
        Path current = target;
        while (current != null) {
            if (Files.exists(current)) {
                return current;
            }
            if (current.equals(stopAt)) {
                break;
            }
            current = current.getParent();
        }
        return null;
    }

    private boolean isLikelyUtf8Text(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return true;
        }
        int inspect = Math.min(bytes.length, 4096);
        int controlCount = 0;
        for (int i = 0; i < inspect; i++) {
            int b = bytes[i] & 0xFF;
            if (b == 0) {
                return false;
            }
            if (b < 0x09 || (b > 0x0D && b < 0x20)) {
                controlCount++;
            }
        }
        return controlCount * 100 / inspect < 5;
    }

    private Path resolveUnderRoot(String... segments) {
        Path current = rootDir;
        for (String seg : segments) {
            current = current.resolve(seg);
        }
        Path normalized = current.normalize();
        if (!normalized.startsWith(rootDir)) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Path escapes workspace root");
        }
        return normalized;
    }
}
