package com.waker.sandbox;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Prevents directory traversal, absolute path escapes, and symlink escapes outside a designated root directory.
 */
public final class SafePathValidator {

    private static final Pattern WINDOWS_DRIVE_PATTERN = Pattern.compile("^[a-zA-Z]:.*");
    private static final Pattern SAFE_SHELL_SUBDIR_PATTERN = Pattern.compile("^[a-zA-Z0-9._/\\-]+$");

    private SafePathValidator() {}

    public static Path resolveWithinRoot(Path rootDir, String candidatePath) {
        Objects.requireNonNull(rootDir, "rootDir must not be null");
        if (candidatePath == null || candidatePath.isBlank()) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "Path must not be blank",
                    Map.of("path", String.valueOf(candidatePath)),
                    null);
        }
        if (candidatePath.indexOf('\0') >= 0) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Null byte in path is not allowed");
        }

        String trimmed = candidatePath.trim();
        String unified = trimmed.replace('\\', '/');
        if (unified.startsWith("/") || WINDOWS_DRIVE_PATTERN.matcher(unified).matches()) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "Absolute paths are not allowed",
                    Map.of("path", candidatePath),
                    null);
        }

        for (String segment : unified.split("/")) {
            if ("..".equals(segment)) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED,
                        "Path traversal segment '..' is not allowed",
                        Map.of("path", candidatePath),
                        null);
            }
        }

        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        if (".".equals(unified) || "./".equals(unified)) {
            verifyRootExistsAndSafe(normalizedRoot, candidatePath);
            return normalizedRoot;
        }

        Path parsedCandidate;
        try {
            parsedCandidate = Path.of(unified);
        } catch (InvalidPathException ex) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid path syntax", Map.of("path", candidatePath), ex);
        }

        if (parsedCandidate.isAbsolute()) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "Absolute paths are not allowed",
                    Map.of("path", candidatePath),
                    null);
        }

        Path resolved = normalizedRoot.resolve(parsedCandidate).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "Resolved path escapes root directory",
                    Map.of("path", candidatePath),
                    null);
        }

        verifyNoSymlinkEscape(normalizedRoot, resolved, candidatePath);
        return resolved;
    }

    /**
     * Validates a relative working directory path for shell execution without requiring local filesystem inspection.
     */
    public static String validateRelativeWorkingDir(String workingDirectory) {
        if (workingDirectory == null || workingDirectory.isBlank()) {
            return ".";
        }
        String trimmed = workingDirectory.trim();
        if (trimmed.indexOf('\0') >= 0) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Null byte in working directory is not allowed");
        }
        String unified = trimmed.replace('\\', '/');
        if (unified.startsWith("/") || WINDOWS_DRIVE_PATTERN.matcher(unified).matches()) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Absolute working directory is not allowed: " + workingDirectory);
        }
        for (String segment : unified.split("/")) {
            if ("..".equals(segment)) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED,
                        "Path traversal '..' in working directory is not allowed: " + workingDirectory);
            }
        }
        if (".".equals(unified) || "./".equals(unified)) {
            return ".";
        }
        if (!SAFE_SHELL_SUBDIR_PATTERN.matcher(unified).matches()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Working directory contains unsupported characters: " + workingDirectory);
        }
        Path normalized = Path.of(unified).normalize();
        String result = normalized.toString().replace('\\', '/');
        return result.isEmpty() ? "." : result;
    }

    public static boolean isWithinRealRoot(Path rootDir, Path candidate) {
        if (rootDir == null || candidate == null) {
            return false;
        }
        try {
            Path realRoot = rootDir.toAbsolutePath().normalize().toRealPath();
            if (Files.isSymbolicLink(candidate)) {
                if (Files.exists(candidate)) {
                    return candidate.toRealPath().startsWith(realRoot);
                }
                Path linkTarget = Files.readSymbolicLink(candidate);
                Path parentReal =
                        candidate.getParent() != null ? candidate.getParent().toRealPath() : realRoot;
                return parentReal.resolve(linkTarget).normalize().startsWith(realRoot);
            }
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return candidate.toRealPath().startsWith(realRoot);
            }
            return candidate
                    .toAbsolutePath()
                    .normalize()
                    .startsWith(rootDir.toAbsolutePath().normalize());
        } catch (IOException ex) {
            return false;
        }
    }

    public static String validateFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "File name must not be blank");
        }
        if (fileName.indexOf('\0') >= 0
                || fileName.contains("/")
                || fileName.contains("\\")
                || ".".equals(fileName)
                || "..".equals(fileName)) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Unsafe file name rejected", Map.of("fileName", fileName), null);
        }
        return fileName;
    }

    private static void verifyRootExistsAndSafe(Path normalizedRoot, String originalInput) {
        if (!Files.exists(normalizedRoot, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            normalizedRoot.toRealPath();
        } catch (IOException ex) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "Failed to resolve workspace root directory",
                    Map.of("path", originalInput),
                    ex);
        }
    }

    private static void verifyNoSymlinkEscape(Path normalizedRoot, Path resolved, String originalInput) {
        if (!Files.exists(normalizedRoot, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Path realRoot = normalizedRoot.toRealPath();
            Path rel = normalizedRoot.relativize(resolved);
            Path cursor = normalizedRoot;
            for (Path part : rel) {
                cursor = cursor.resolve(part);
                if (Files.isSymbolicLink(cursor)) {
                    verifySymlinkTargetWithinRoot(realRoot, cursor, originalInput);
                } else if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                    Path realCursor = cursor.toRealPath();
                    if (!realCursor.startsWith(realRoot)) {
                        throw new WakerException(
                                ErrorCode.PATH_TRAVERSAL_DENIED,
                                "Resolved path escapes root directory",
                                Map.of("path", originalInput),
                                null);
                    }
                } else {
                    break;
                }
            }
        } catch (WakerException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "Failed to verify real path under root directory",
                    Map.of("path", originalInput),
                    ex);
        }
    }

    private static void verifySymlinkTargetWithinRoot(Path realRoot, Path symlink, String originalInput)
            throws IOException {
        if (Files.exists(symlink)) {
            Path realTarget = symlink.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED,
                        "Symlink target escapes root directory",
                        Map.of("path", originalInput),
                        null);
            }
            return;
        }

        // Dangling symlink: resolve relative to parent's real path and verify nearest existing ancestor too.
        Path linkTarget = Files.readSymbolicLink(symlink);
        Path parentReal = symlink.getParent() != null ? symlink.getParent().toRealPath() : realRoot;
        Path normalizedTarget = parentReal.resolve(linkTarget).normalize();
        if (!normalizedTarget.startsWith(realRoot)) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "Dangling symlink target escapes root directory",
                    Map.of("path", originalInput),
                    null);
        }
        Path ancestor = findNearestExistingNoFollow(normalizedTarget);
        if (ancestor != null && !ancestor.toRealPath().startsWith(realRoot)) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "Dangling symlink ancestor escapes root directory",
                    Map.of("path", originalInput),
                    null);
        }
    }

    private static Path findNearestExistingNoFollow(Path path) {
        Path cursor = path;
        while (cursor != null) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                return cursor;
            }
            cursor = cursor.getParent();
        }
        return null;
    }
}
