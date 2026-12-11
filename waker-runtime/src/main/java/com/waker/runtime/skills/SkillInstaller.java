package com.waker.runtime.skills;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Safely installs {@code .skill} / {@code .zip} skill archives into a target skills root.
 *
 * <p>Security & atomicity guarantees:
 * <ul>
 *   <li>Rejects ZipSlip ({@code ..}, absolute paths, drive prefixes, NUL bytes, symlink entries via
 *       both ZIP Central Directory Unix mode {@code 0120000} and extra field checks).
 *   <li>Rejects ZipBombs via streaming bounds on entry count, single-entry uncompressed size, and
 *       total uncompressed size (no unbounded {@code readAllBytes()}).
 *   <li>Strictly validates {@code SKILL.md} existence and YAML frontmatter before commit.
 *   <li>Stages extraction into an isolated directory and atomically commits; rolls back to the
 *       previous skill directory cleanly if any commit or post-commit step fails.
 * </ul>
 */
public final class SkillInstaller {

    public static final int DEFAULT_MAX_ENTRIES = 1_000;
    public static final long DEFAULT_MAX_ENTRY_BYTES = 2L * 1024 * 1024;
    public static final long DEFAULT_MAX_TOTAL_UNCOMPRESSED_BYTES = 10L * 1024 * 1024;

    private static final int UNIX_FILE_TYPE_MASK = 0170000;
    private static final int UNIX_SYMLINK_MODE = 0120000;
    private static final int STREAM_BUFFER_SIZE = 8192;
    private static final int ZIP_EOCD_SIG = 0x06054b50;
    private static final int ZIP_CD_SIG = 0x02014b50;

    @FunctionalInterface
    public interface PostCommitHook {
        void afterCommit(SkillMetadata installedMetadata, Path targetSkillDir);
    }

    public record ArchiveLimits(int maxEntries, long maxEntryBytes, long maxTotalUncompressedBytes) {
        public ArchiveLimits {
            if (maxEntries < 1) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "maxEntries must be >= 1");
            }
            if (maxEntryBytes < 1L) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "maxEntryBytes must be >= 1");
            }
            if (maxTotalUncompressedBytes < maxEntryBytes) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "maxTotalUncompressedBytes must be >= maxEntryBytes");
            }
        }

        public static ArchiveLimits defaults() {
            return new ArchiveLimits(
                    DEFAULT_MAX_ENTRIES, DEFAULT_MAX_ENTRY_BYTES, DEFAULT_MAX_TOTAL_UNCOMPRESSED_BYTES);
        }
    }

    private final ArchiveLimits limits;
    private final ConcurrentHashMap<String, ReentrantLock> skillLocks = new ConcurrentHashMap<>();

    public SkillInstaller() {
        this(ArchiveLimits.defaults());
    }

    public SkillInstaller(ArchiveLimits limits) {
        this.limits = Objects.requireNonNull(limits, "limits must not be null");
    }

    public ArchiveLimits limits() {
        return limits;
    }

    public SkillMetadata installArchive(Path archivePath, Path targetSkillsRoot, boolean overwrite) {
        Objects.requireNonNull(archivePath, "archivePath must not be null");
        String fileName = archivePath.getFileName() == null
                ? ""
                : archivePath.getFileName().toString();
        validateArchiveFileName(fileName);
        if (!Files.isRegularFile(archivePath)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Skill archive not found: " + archivePath);
        }
        try {
            byte[] bytes = Files.readAllBytes(archivePath);
            return installZip(bytes, targetSkillsRoot, overwrite, null);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to read skill archive: " + archivePath, ex);
        }
    }

    public SkillMetadata installZip(byte[] archiveBytes, Path targetSkillsRoot) {
        return installZip(archiveBytes, targetSkillsRoot, true, null);
    }

    public SkillMetadata installZip(byte[] archiveBytes, Path targetSkillsRoot, boolean overwrite) {
        return installZip(archiveBytes, targetSkillsRoot, overwrite, null);
    }

    public SkillMetadata installZip(
            byte[] archiveBytes, Path targetSkillsRoot, boolean overwrite, PostCommitHook postCommitHook) {
        Objects.requireNonNull(targetSkillsRoot, "targetSkillsRoot must not be null");
        if (archiveBytes == null || archiveBytes.length == 0) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Skill archive must not be empty");
        }

        inspectCentralDirectoryForSymlinksAndLimits(archiveBytes);

        Path normalizedRoot = targetSkillsRoot.toAbsolutePath().normalize();
        try {
            Files.createDirectories(normalizedRoot);
        } catch (IOException ex) {
            throw new WakerException(
                    ErrorCode.STORAGE_ERROR, "Failed to prepare skills root directory: " + normalizedRoot, ex);
        }

        Path stagingRoot = null;
        try {
            stagingRoot = Files.createTempDirectory(normalizedRoot, ".waker-skill-staging-");
            Path extractDir = stagingRoot.resolve("extract");
            Files.createDirectories(extractDir);

            ExtractionSummary summary = extractArchiveToStaging(archiveBytes, extractDir);
            Path stagedSkillDir = resolveAndValidateSkillRoot(extractDir, summary);
            Path stagedSkillMd = stagedSkillDir.resolve(SkillCatalog.SKILL_FILENAME);
            String skillRaw = Files.readString(stagedSkillMd, StandardCharsets.UTF_8);
            SkillFrontmatterParser.ParsedSkill parsed = SkillFrontmatterParser.parseStrict(skillRaw, stagedSkillMd);
            String safeSkillName =
                    SkillFrontmatterParser.validateSkillName(parsed.metadata().name());

            Path targetSkillDir = resolveTargetSkillDir(normalizedRoot, safeSkillName);
            return commitWithRollback(
                    normalizedRoot, targetSkillDir, stagedSkillDir, parsed, overwrite, postCommitHook);
        } catch (WakerException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to install skill archive", ex);
        } finally {
            deleteRecursivelyQuietly(stagingRoot);
        }
    }

    public static void validateArchiveFileName(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Skill archive filename must not be blank");
        }
        String lower = filename.trim().toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".zip") && !lower.endsWith(".skill")) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Unsupported skill archive extension (expected .zip or .skill): " + filename);
        }
    }

    private SkillMetadata commitWithRollback(
            Path normalizedRoot,
            Path targetSkillDir,
            Path stagedSkillDir,
            SkillFrontmatterParser.ParsedSkill parsed,
            boolean overwrite,
            PostCommitHook postCommitHook)
            throws IOException {
        String safeSkillName = parsed.metadata().name();
        ReentrantLock lock =
                skillLocks.computeIfAbsent(normalizedRoot + "::" + safeSkillName, ignored -> new ReentrantLock());
        lock.lock();
        Path backupDir = null;
        boolean movedNewToTarget = false;
        try {
            if (Files.exists(targetSkillDir)) {
                if (!overwrite) {
                    throw new WakerException(ErrorCode.CONFLICT, "Skill already exists: " + safeSkillName);
                }
                backupDir = normalizedRoot.resolve(".waker-skill-backup-" + safeSkillName + "-" + UUID.randomUUID());
                moveDirectory(targetSkillDir, backupDir);
            }

            moveDirectory(stagedSkillDir, targetSkillDir);
            movedNewToTarget = true;

            Path finalSkillMd = targetSkillDir.resolve(SkillCatalog.SKILL_FILENAME);
            SkillMetadata installed = SkillFrontmatterParser.parseStrict(
                            Files.readString(finalSkillMd, StandardCharsets.UTF_8), finalSkillMd)
                    .metadata();
            if (postCommitHook != null) {
                postCommitHook.afterCommit(installed, targetSkillDir);
            }

            deleteRecursivelyQuietly(backupDir);
            return installed;
        } catch (RuntimeException | Error | IOException ex) {
            if (movedNewToTarget) {
                deleteRecursivelyQuietly(targetSkillDir);
            }
            if (backupDir != null && Files.exists(backupDir) && !Files.exists(targetSkillDir)) {
                try {
                    moveDirectory(backupDir, targetSkillDir);
                } catch (IOException restoreEx) {
                    ex.addSuppressed(restoreEx);
                }
            }
            deleteRecursivelyQuietly(backupDir);
            if (ex instanceof WakerException wakerEx) {
                throw wakerEx;
            }
            if (ex instanceof IOException ioEx) {
                throw ioEx;
            }
            throw new WakerException(
                    ErrorCode.STORAGE_ERROR,
                    "Skill installation commit failed for '" + safeSkillName + "' and rolled back: " + ex.getMessage(),
                    ex);
        } finally {
            lock.unlock();
        }
    }

    private ExtractionSummary extractArchiveToStaging(byte[] archiveBytes, Path extractDir) throws IOException {
        Path normalizedExtractDir = extractDir.toAbsolutePath().normalize();
        Set<String> topLevelEntries = new LinkedHashSet<>();
        Set<String> skillMdEntries = new LinkedHashSet<>();
        int entryCount = 0;
        long totalUncompressedBytes = 0L;
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(archiveBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > limits.maxEntries()) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT,
                            "Skill archive exceeds maximum entry count (" + limits.maxEntries() + ")");
                }

                String rawName = entry.getName();
                String normalizedEntry = validateAndNormalizeEntryName(entry, rawName);
                if (normalizedEntry.isEmpty()) {
                    continue;
                }

                int firstSlash = normalizedEntry.indexOf('/');
                String topLevel = firstSlash < 0 ? normalizedEntry : normalizedEntry.substring(0, firstSlash);
                topLevelEntries.add(topLevel);

                Path targetPath = normalizedExtractDir.resolve(normalizedEntry).normalize();
                if (!targetPath.startsWith(normalizedExtractDir) || targetPath.equals(normalizedExtractDir)) {
                    throw new WakerException(
                            ErrorCode.PATH_TRAVERSAL_DENIED, "ZipSlip path traversal rejected: " + rawName);
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(targetPath);
                    continue;
                }

                if (targetPath.getParent() != null) {
                    Files.createDirectories(targetPath.getParent());
                }

                long entryBytes = 0L;
                try (OutputStream out = Files.newOutputStream(targetPath)) {
                    int read;
                    while ((read = zis.read(buffer)) != -1) {
                        entryBytes += read;
                        if (entryBytes > limits.maxEntryBytes()) {
                            throw new WakerException(
                                    ErrorCode.INVALID_ARGUMENT,
                                    "Skill archive entry '" + rawName + "' exceeds maximum file size ("
                                            + limits.maxEntryBytes() + " bytes)");
                        }
                        totalUncompressedBytes += read;
                        if (totalUncompressedBytes > limits.maxTotalUncompressedBytes()) {
                            throw new WakerException(
                                    ErrorCode.INVALID_ARGUMENT,
                                    "Skill archive exceeds maximum total uncompressed size ("
                                            + limits.maxTotalUncompressedBytes() + " bytes)");
                        }
                        out.write(buffer, 0, read);
                    }
                }

                if (Files.isSymbolicLink(targetPath)) {
                    throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Extracted symlink rejected: " + rawName);
                }

                if (SkillCatalog.SKILL_FILENAME.equals(normalizedEntry)
                        || normalizedEntry.endsWith("/" + SkillCatalog.SKILL_FILENAME)) {
                    skillMdEntries.add(normalizedEntry);
                }
            }
        } catch (WakerException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Failed to read skill ZIP archive", ex);
        }

        return new ExtractionSummary(topLevelEntries, skillMdEntries);
    }

    private static Path resolveAndValidateSkillRoot(Path extractDir, ExtractionSummary summary) {
        if (summary.skillMdEntries.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Skill archive must contain SKILL.md");
        }
        if (summary.skillMdEntries.contains(SkillCatalog.SKILL_FILENAME)) {
            if (summary.skillMdEntries.size() > 1) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Skill archive must not contain multiple SKILL.md files");
            }
            return extractDir;
        }
        if (summary.skillMdEntries.size() != 1 || summary.topLevelEntries.size() != 1) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Skill archive must contain a single skill root with SKILL.md, found: " + summary.skillMdEntries);
        }
        String singleSkillMd = summary.skillMdEntries.iterator().next();
        String expectedTopDir = summary.topLevelEntries.iterator().next();
        if (!singleSkillMd.equals(expectedTopDir + "/" + SkillCatalog.SKILL_FILENAME)) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "SKILL.md must reside at archive root or direct child folder, found: " + singleSkillMd);
        }
        return extractDir.resolve(expectedTopDir);
    }

    private static String validateAndNormalizeEntryName(ZipEntry entry, String entryName) {
        if (entryName == null || entryName.isBlank()) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Blank ZIP entry name rejected");
        }
        if (entryName.indexOf('\0') >= 0
                || entryName.startsWith("/")
                || entryName.startsWith("\\")
                || (entryName.length() >= 2 && Character.isLetter(entryName.charAt(0)) && entryName.charAt(1) == ':')) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Unsafe ZIP entry path rejected: " + entryName);
        }
        byte[] extra = entry.getExtra();
        if (extra != null && isSymlinkExtra(extra)) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Symbolic link entry rejected in skill archive: " + entryName);
        }

        String normalized = entryName.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty() || ".".equals(normalized)) {
            return "";
        }

        String[] segments = normalized.split("/");
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED, "Unsafe ZIP entry segment rejected: " + entryName);
            }
        }
        return normalized;
    }

    private void inspectCentralDirectoryForSymlinksAndLimits(byte[] archiveBytes) {
        int eocdOffset = findEndOfCentralDirectory(archiveBytes);
        if (eocdOffset < 0) {
            return;
        }
        ByteBuffer buf = ByteBuffer.wrap(archiveBytes).order(ByteOrder.LITTLE_ENDIAN);
        int totalEntries = Short.toUnsignedInt(buf.getShort(eocdOffset + 10));
        if (totalEntries > limits.maxEntries()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Skill archive central directory exceeds maximum entry count (" + limits.maxEntries() + ")");
        }
        int cdSize = buf.getInt(eocdOffset + 12);
        int cdOffset = buf.getInt(eocdOffset + 16);
        if (cdOffset < 0 || cdSize < 0 || cdOffset + cdSize > archiveBytes.length) {
            return;
        }

        int pos = cdOffset;
        int limit = cdOffset + cdSize;
        while (pos + 46 <= limit) {
            int sig = buf.getInt(pos);
            if (sig != ZIP_CD_SIG) {
                break;
            }
            int versionMadeBy = Short.toUnsignedInt(buf.getShort(pos + 4));
            int creatorOs = (versionMadeBy >>> 8) & 0xFF;
            int fileNameLen = Short.toUnsignedInt(buf.getShort(pos + 28));
            int extraLen = Short.toUnsignedInt(buf.getShort(pos + 30));
            int commentLen = Short.toUnsignedInt(buf.getShort(pos + 32));
            int externalAttrs = buf.getInt(pos + 38);
            int unixMode = (externalAttrs >>> 16) & 0xFFFF;
            if ((unixMode & UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK_MODE
                    && (creatorOs == 3 || creatorOs == 19 || unixMode != 0)) {
                String entryName = pos + 46 + fileNameLen <= archiveBytes.length
                        ? new String(archiveBytes, pos + 46, fileNameLen, StandardCharsets.UTF_8)
                        : "<unknown>";
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED, "Symbolic link entry rejected in skill archive: " + entryName);
            }
            pos += 46 + fileNameLen + extraLen + commentLen;
        }
    }

    private static int findEndOfCentralDirectory(byte[] bytes) {
        int minOffset = Math.max(0, bytes.length - 65557);
        for (int i = bytes.length - 22; i >= minOffset; i--) {
            if (bytes[i] == 0x50 && bytes[i + 1] == 0x4b && bytes[i + 2] == 0x05 && bytes[i + 3] == 0x06) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isSymlinkExtra(byte[] extra) {
        String asAscii = new String(extra, StandardCharsets.ISO_8859_1);
        return asAscii.contains("SYMLINK") || (extra.length >= 4 && ((extra[3] & 0xF0) << 8) == UNIX_SYMLINK_MODE);
    }

    static Path resolveTargetSkillDir(Path normalizedRoot, String safeSkillName) {
        Path resolved = normalizedRoot.resolve(safeSkillName).normalize();
        if (!resolved.startsWith(normalizedRoot) || resolved.equals(normalizedRoot)) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Skill name escapes target skills root: " + safeSkillName);
        }
        return resolved;
    }

    private static void moveDirectory(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private record ExtractionSummary(Set<String> topLevelEntries, Set<String> skillMdEntries) {}
}
