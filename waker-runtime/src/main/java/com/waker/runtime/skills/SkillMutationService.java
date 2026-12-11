package com.waker.runtime.skills;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe service managing skill archive installation, enabling/disabling, uninstallation,
 * publication, and version rollback on a writable skills root, synchronized with {@link SkillCatalog}.
 */
public final class SkillMutationService {

    private final Path skillsRoot;
    private final SkillInstaller installer;
    private final SkillCatalog catalog;
    private final ConcurrentHashMap<String, Deque<String>> historySnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> mutationLocks = new ConcurrentHashMap<>();

    public SkillMutationService(Path skillsRoot) {
        this(skillsRoot, new SkillInstaller(), null);
    }

    public SkillMutationService(Path skillsRoot, SkillInstaller installer, SkillCatalog catalog) {
        this.skillsRoot = Objects.requireNonNull(skillsRoot, "skillsRoot must not be null")
                .toAbsolutePath()
                .normalize();
        this.installer = Objects.requireNonNull(installer, "installer must not be null");
        this.catalog = catalog;
    }

    public SkillMetadata installArchive(byte[] archiveBytes, String filename, boolean overwrite) {
        if (filename != null && !filename.isBlank()) {
            SkillInstaller.validateArchiveFileName(filename);
        }
        return installArchive(archiveBytes, overwrite, null);
    }

    public SkillMetadata installArchive(
            byte[] archiveBytes, boolean overwrite, SkillInstaller.PostCommitHook postCommitHook) {
        SkillMetadata installed = installer.installZip(archiveBytes, skillsRoot, overwrite, postCommitHook);
        reloadCatalogIfPresent();
        return installed;
    }

    public SkillMetadata installArchive(Path archivePath, boolean overwrite) {
        SkillMetadata installed = installer.installArchive(archivePath, skillsRoot, overwrite);
        reloadCatalogIfPresent();
        return installed;
    }

    public void enableSkill(String skillName) {
        String safeName = SkillFrontmatterParser.validateSkillName(skillName);
        ReentrantLock lock = lockFor(safeName);
        lock.lock();
        try {
            Path skillDir = requireExistingSkillDir(safeName);
            Path marker = skillDir.resolve(SkillCatalog.DISABLED_MARKER);
            Files.deleteIfExists(marker);
            reloadCatalogIfPresent();
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to enable skill " + safeName, ex);
        } finally {
            lock.unlock();
        }
    }

    public void disableSkill(String skillName) {
        String safeName = SkillFrontmatterParser.validateSkillName(skillName);
        ReentrantLock lock = lockFor(safeName);
        lock.lock();
        try {
            Path skillDir = requireExistingSkillDir(safeName);
            Path marker = skillDir.resolve(SkillCatalog.DISABLED_MARKER);
            if (!Files.exists(marker)) {
                Files.writeString(marker, "disabled\n", StandardCharsets.UTF_8);
            }
            reloadCatalogIfPresent();
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to disable skill " + safeName, ex);
        } finally {
            lock.unlock();
        }
    }

    public boolean uninstallSkill(String skillName) {
        String safeName = SkillFrontmatterParser.validateSkillName(skillName);
        ReentrantLock lock = lockFor(safeName);
        lock.lock();
        try {
            Path skillDir = SkillInstaller.resolveTargetSkillDir(skillsRoot, safeName);
            if (!Files.exists(skillDir)) {
                return false;
            }
            SkillInstaller.deleteRecursivelyQuietly(skillDir);
            historySnapshots.remove(safeName);
            reloadCatalogIfPresent();
            return true;
        } finally {
            lock.unlock();
        }
    }

    public SkillMetadata publish(String skillName, String markdownContent) {
        String safeName = SkillFrontmatterParser.validateSkillName(skillName);
        SkillFrontmatterParser.ParsedSkill parsed = SkillFrontmatterParser.parseStrict(markdownContent, null);
        if (!safeName.equals(parsed.metadata().name())) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Skill name mismatch between argument '" + safeName + "' and SKILL.md frontmatter '"
                            + parsed.metadata().name() + "'");
        }

        ReentrantLock lock = lockFor(safeName);
        lock.lock();
        try {
            Path skillDir = SkillInstaller.resolveTargetSkillDir(skillsRoot, safeName);
            Path skillFile = skillDir.resolve(SkillCatalog.SKILL_FILENAME);
            Files.createDirectories(skillDir);

            String previous = null;
            if (Files.exists(skillFile)) {
                previous = Files.readString(skillFile, StandardCharsets.UTF_8);
            }
            Path tempFile = Files.createTempFile(skillDir, ".SKILL-", ".tmp");
            try {
                Files.writeString(tempFile, markdownContent, StandardCharsets.UTF_8);
                Files.move(
                        tempFile,
                        skillFile,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tempFile, skillFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tempFile);
            }

            if (previous != null) {
                historySnapshots
                        .computeIfAbsent(safeName, ignored -> new ConcurrentLinkedDeque<>())
                        .push(previous);
            }
            reloadCatalogIfPresent();
            return SkillFrontmatterParser.parseStrict(markdownContent, skillFile)
                    .metadata();
        } catch (WakerException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to publish skill " + safeName, ex);
        } finally {
            lock.unlock();
        }
    }

    public SkillMetadata rollback(String skillName) {
        String safeName = SkillFrontmatterParser.validateSkillName(skillName);
        ReentrantLock lock = lockFor(safeName);
        lock.lock();
        try {
            Deque<String> stack = historySnapshots.get(safeName);
            if (stack == null || stack.isEmpty()) {
                throw new WakerException(
                        ErrorCode.CONFLICT, "No previous version available to rollback for skill: " + safeName);
            }
            String previous = stack.pop();
            Path skillDir = requireExistingSkillDir(safeName);
            Path skillFile = skillDir.resolve(SkillCatalog.SKILL_FILENAME);
            Files.writeString(skillFile, previous, StandardCharsets.UTF_8);
            reloadCatalogIfPresent();
            return SkillFrontmatterParser.parseStrict(previous, skillFile).metadata();
        } catch (WakerException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to rollback skill " + safeName, ex);
        } finally {
            lock.unlock();
        }
    }

    public Path skillsRoot() {
        return skillsRoot;
    }

    private Path requireExistingSkillDir(String safeName) {
        Path skillDir = SkillInstaller.resolveTargetSkillDir(skillsRoot, safeName);
        Path skillFile = skillDir.resolve(SkillCatalog.SKILL_FILENAME);
        if (!Files.isDirectory(skillDir) || !Files.isRegularFile(skillFile)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Skill not found in root: " + safeName);
        }
        return skillDir;
    }

    private ReentrantLock lockFor(String safeName) {
        return mutationLocks.computeIfAbsent(safeName, ignored -> new ReentrantLock());
    }

    private void reloadCatalogIfPresent() {
        if (catalog != null) {
            catalog.reload();
        }
    }
}
