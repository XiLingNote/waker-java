package com.waker.runtime.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillInstallerAndMutationTest {

    @TempDir
    Path tempDir;

    @Test
    void installsDotSkillAndZipArchivesSafely() throws IOException {
        Path skillsRoot = tempDir.resolve("skills");
        byte[] archive = buildZip(Map.of(
                "code-review/SKILL.md",
                """
                        ---
                        name: code-review
                        description: Review PR diffs thoroughly
                        category: engineering
                        version: 1.0.0
                        tags: [git, review]
                        ---
                        Check invariants and tests.
                        """,
                "code-review/references/checklist.md",
                "- Check concurrency locks"));

        Path dotSkillFile = tempDir.resolve("code-review.skill");
        Files.write(dotSkillFile, archive);

        SkillCatalog catalog = SkillCatalog.fromRoots(List.of(new SkillCatalog.SkillRoot("shared", skillsRoot)));
        SkillInstaller installer = new SkillInstaller();
        SkillMutationService mutationService = new SkillMutationService(skillsRoot, installer, catalog);

        SkillMetadata installed = mutationService.installArchive(dotSkillFile, false);
        assertEquals("code-review", installed.name());
        assertTrue(Files.isRegularFile(skillsRoot.resolve("code-review/SKILL.md")));
        assertTrue(Files.isRegularFile(skillsRoot.resolve("code-review/references/checklist.md")));
        assertEquals(1, catalog.listEnabled().size());
        assertTrue(catalog.describeSkill("code-review").bodyMarkdown().contains("Check invariants and tests."));
    }

    @Test
    void blocksZipSlipAndSymlinksInExtraOrCentralDirectory() throws IOException {
        Path skillsRoot = tempDir.resolve("skills");
        SkillInstaller installer = new SkillInstaller();

        // 1. '..' traversal
        byte[] dotDotZip = buildZip(Map.of(
                "SKILL.md", "---\nname: evil\ndescription: x\n---\nbody",
                "../../outside.txt", "pwned"));
        assertEquals(
                ErrorCode.PATH_TRAVERSAL_DENIED,
                assertThrows(WakerException.class, () -> installer.installZip(dotDotZip, skillsRoot))
                        .errorCode());
        assertFalse(Files.exists(tempDir.resolve("outside.txt")));

        // 2. Absolute path
        byte[] absZip = buildZip(Map.of(
                "SKILL.md", "---\nname: evil\ndescription: x\n---\nbody",
                "/etc/passwd", "pwned"));
        assertEquals(
                ErrorCode.PATH_TRAVERSAL_DENIED,
                assertThrows(WakerException.class, () -> installer.installZip(absZip, skillsRoot))
                        .errorCode());

        // 3. Symlink encoded in extra field
        ByteArrayOutputStream extraBaos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(extraBaos)) {
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write("---\nname: sym\ndescription: x\n---\nbody".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            ZipEntry symEntry = new ZipEntry("link.txt");
            symEntry.setExtra("SYMLINK".getBytes(StandardCharsets.ISO_8859_1));
            zos.putNextEntry(symEntry);
            zos.write("/etc/shadow".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertEquals(
                ErrorCode.PATH_TRAVERSAL_DENIED,
                assertThrows(WakerException.class, () -> installer.installZip(extraBaos.toByteArray(), skillsRoot))
                        .errorCode());

        // 4. Real Unix symlink mode (0120000) encoded in ZIP Central Directory externalFileAttributes
        byte[] baseZip = buildZip(Map.of(
                "SKILL.md", "---\nname: real-sym\ndescription: x\n---\nbody",
                "escape-link", "/etc/passwd"));
        byte[] unixSymlinkZip = markEntryAsUnixSymlinkInCentralDirectory(baseZip, "escape-link");
        assertEquals(
                ErrorCode.PATH_TRAVERSAL_DENIED,
                assertThrows(WakerException.class, () -> installer.installZip(unixSymlinkZip, skillsRoot))
                        .errorCode());
    }

    @Test
    void blocksZipBombsByEntryCountSingleFileSizeAndTotalSize() throws IOException {
        Path skillsRoot = tempDir.resolve("skills");
        SkillInstaller tightInstaller = new SkillInstaller(new SkillInstaller.ArchiveLimits(3, 128, 256));

        // Exceeds maxEntries (4 > 3)
        byte[] tooManyEntries = buildZip(Map.of(
                "SKILL.md", "---\nname: many\ndescription: d\n---\nb",
                "a.txt", "1",
                "b.txt", "2",
                "c.txt", "3"));
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(WakerException.class, () -> tightInstaller.installZip(tooManyEntries, skillsRoot))
                        .errorCode());

        // Single entry exceeds maxEntryBytes (200 > 128)
        byte[] oversizedFile =
                buildZip(Map.of("SKILL.md", "---\nname: big\ndescription: d\n---\nb", "big.txt", "x".repeat(200)));
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(WakerException.class, () -> tightInstaller.installZip(oversizedFile, skillsRoot))
                        .errorCode());

        // Total uncompressed size exceeds maxTotalUncompressedBytes (3 entries * 100 > 256)
        byte[] oversizedTotal = buildZip(Map.of(
                "SKILL.md", "---\nname: tot\ndescription: d\n---\n" + "a".repeat(70),
                "f1.txt", "b".repeat(110),
                "f2.txt", "c".repeat(110)));
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(WakerException.class, () -> tightInstaller.installZip(oversizedTotal, skillsRoot))
                        .errorCode());
    }

    @Test
    void rejectsMissingOrInvalidSkillMdAndRollsBackAtomicallyOnFailure() throws IOException {
        Path skillsRoot = tempDir.resolve("skills");
        SkillInstaller installer = new SkillInstaller();

        // Missing SKILL.md rejected
        byte[] noSkillMd = buildZip(Map.of("README.md", "hello"));
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(WakerException.class, () -> installer.installZip(noSkillMd, skillsRoot))
                        .errorCode());

        // Install v1 cleanly
        byte[] v1Zip = buildZip(Map.of(
                "deploy-guard/SKILL.md",
                """
                        ---
                        name: deploy-guard
                        description: Deployment guard v1
                        version: 1.0.0
                        ---
                        V1_INSTRUCTIONS
                        """,
                "deploy-guard/references/v1.md",
                "keep-me-v1"));
        installer.installZip(v1Zip, skillsRoot, false);

        // Attempt v2 upgrade that fails during post-commit hook -> must atomically restore v1
        byte[] v2Zip = buildZip(Map.of(
                "deploy-guard/SKILL.md",
                """
                        ---
                        name: deploy-guard
                        description: Deployment guard v2
                        version: 2.0.0
                        ---
                        V2_INSTRUCTIONS
                        """,
                "deploy-guard/references/v2.md",
                "new-v2"));

        assertThrows(
                WakerException.class,
                () -> installer.installZip(v2Zip, skillsRoot, true, (meta, dir) -> {
                    throw new IllegalStateException("Simulated verification failure after staging swap");
                }));

        String currentSkillMd = Files.readString(skillsRoot.resolve("deploy-guard/SKILL.md"), StandardCharsets.UTF_8);
        assertTrue(currentSkillMd.contains("V1_INSTRUCTIONS"));
        assertTrue(Files.exists(skillsRoot.resolve("deploy-guard/references/v1.md")));
        assertFalse(Files.exists(skillsRoot.resolve("deploy-guard/references/v2.md")));

        // Verify no leftover staging/backup temp directories remain
        try (var children = Files.list(skillsRoot)) {
            List<String> names = children.map(p -> p.getFileName().toString()).toList();
            assertEquals(List.of("deploy-guard"), names);
        }
    }

    @Test
    void supportsEnableDisablePublishRollbackAndUninstall() {
        Path skillsRoot = tempDir.resolve("skills");
        SkillCatalog catalog = SkillCatalog.fromRoots(List.of(new SkillCatalog.SkillRoot("shared", skillsRoot)));
        SkillMutationService service = new SkillMutationService(skillsRoot, new SkillInstaller(), catalog);

        String v1 =
                """
                ---
                name: ops-triage
                description: Triage production alerts v1
                version: 1.0.0
                ---
                Step 1: Check error budget.
                """;
        String v2 =
                """
                ---
                name: ops-triage
                description: Triage production alerts v2
                version: 2.0.0
                ---
                Step 1: Check error budget and p99 latency.
                """;

        service.publish("ops-triage", v1);
        assertEquals("1.0.0", catalog.findMetadata("ops-triage").orElseThrow().version());

        service.publish("ops-triage", v2);
        assertEquals("2.0.0", catalog.findMetadata("ops-triage").orElseThrow().version());

        service.disableSkill("ops-triage");
        assertFalse(catalog.findMetadata("ops-triage").orElseThrow().enabled());
        assertTrue(catalog.listEnabled().isEmpty());

        service.enableSkill("ops-triage");
        assertTrue(catalog.findMetadata("ops-triage").orElseThrow().enabled());
        assertEquals(1, catalog.listEnabled().size());

        SkillMetadata rolledBack = service.rollback("ops-triage");
        assertEquals("1.0.0", rolledBack.version());
        assertEquals("1.0.0", catalog.findMetadata("ops-triage").orElseThrow().version());

        assertTrue(service.uninstallSkill("ops-triage"));
        assertTrue(catalog.listAll().isEmpty());
        assertFalse(Files.exists(skillsRoot.resolve("ops-triage")));
    }

    private static byte[] buildZip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[] markEntryAsUnixSymlinkInCentralDirectory(byte[] zipBytes, String targetEntryName) {
        byte[] copy = zipBytes.clone();
        ByteBuffer buf = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
        int eocd = -1;
        for (int i = copy.length - 22; i >= 0; i--) {
            if (copy[i] == 0x50 && copy[i + 1] == 0x4b && copy[i + 2] == 0x05 && copy[i + 3] == 0x06) {
                eocd = i;
                break;
            }
        }
        int cdSize = buf.getInt(eocd + 12);
        int cdOffset = buf.getInt(eocd + 16);
        int pos = cdOffset;
        while (pos + 46 <= cdOffset + cdSize) {
            if (buf.getInt(pos) != 0x02014b50) {
                break;
            }
            int nameLen = Short.toUnsignedInt(buf.getShort(pos + 28));
            int extraLen = Short.toUnsignedInt(buf.getShort(pos + 30));
            int commentLen = Short.toUnsignedInt(buf.getShort(pos + 32));
            String name = new String(copy, pos + 46, nameLen, StandardCharsets.UTF_8);
            if (targetEntryName.equals(name)) {
                buf.putShort(pos + 4, (short) ((3 << 8) | 20));
                buf.putInt(pos + 38, 0120777 << 16);
            }
            pos += 46 + nameLen + extraLen + commentLen;
        }
        return copy;
    }
}
