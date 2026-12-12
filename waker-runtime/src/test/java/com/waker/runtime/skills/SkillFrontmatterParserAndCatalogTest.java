package com.waker.runtime.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.SkillBox;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.tool.Toolkit;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillFrontmatterParserAndCatalogTest {

    @TempDir
    Path tempDir;

    @Test
    void parsesFrontmatterAndSupportsStrictValidation() {
        String content =
                """
                ---
                name: "sql-audit"
                description: 'Audit SQL migrations for safety'
                category: database
                version: 2.1.0
                license: Apache-2.0
                tags:
                  - sql
                  - security
                owner: platform-team
                ---
                # Instructions
                1. Never allow unindexed full-table scans.
                """;

        SkillFrontmatterParser.ParsedSkill parsed =
                SkillFrontmatterParser.parseStrict(content, tempDir.resolve("sql-audit/SKILL.md"));
        SkillMetadata meta = parsed.metadata();
        assertEquals("sql-audit", meta.name());
        assertEquals("Audit SQL migrations for safety", meta.description());
        assertEquals("database", meta.category());
        assertEquals("2.1.0", meta.version());
        assertEquals("Apache-2.0", meta.license());
        assertEquals(List.of("sql", "security"), meta.tags());
        assertEquals("platform-team", meta.extraMetadata().get("owner"));
        assertTrue(meta.enabled());
        assertTrue(parsed.bodyMarkdown().contains("Never allow unindexed full-table scans."));

        // Missing closing delimiter or missing name rejected in strict mode
        assertThrows(WakerException.class, () -> SkillFrontmatterParser.parseStrict("---\nname: broken\n# body", null));
        assertThrows(
                WakerException.class,
                () -> SkillFrontmatterParser.parseStrict("# Plain markdown without frontmatter", null));
        assertThrows(
                WakerException.class,
                () -> SkillFrontmatterParser.parseStrict("---\nname: ../evil\ndescription: x\n---\nbody", null));
    }

    @Test
    void loadsProgressivelyAcrossMultiRootsAndBlocksPathTraversal() throws IOException {
        Path builtinRoot = tempDir.resolve("builtin");
        Path sharedRoot = tempDir.resolve("shared");
        Path employeeRoot = tempDir.resolve("employee");

        writeSkill(
                builtinRoot,
                "sql-audit",
                """
                        ---
                        name: sql-audit
                        description: Builtin SQL analyzer
                        category: data
                        version: 1.0.0
                        tags: [sql, review]
                        ---
                        SECRET_INSTRUCTION_DO_NOT_EXPOSE_IN_INDEX_V1
                        """,
                "references/checklist.md",
                "Check foreign keys first.");

        // Higher-priority employee root overrides builtin sql-audit
        writeSkill(
                employeeRoot,
                "sql-audit",
                """
                        ---
                        name: sql-audit
                        description: Custom SQL migration reviewer
                        category: database
                        version: 2.0.0
                        tags: [sql, migration]
                        ---
                        FULL_BODY_STEP_1_CHECK_LOCKS
                        """,
                "references/checklist.md",
                "Check online DDL locks first.");

        writeSkill(
                sharedRoot,
                "disabled-skill",
                """
                        ---
                        name: disabled-skill
                        description: Should be hidden
                        enabled: false
                        ---
                        HIDDEN_BODY
                        """,
                null,
                null);

        Path outsideSecret = tempDir.resolve("host-secret.txt");
        Files.writeString(outsideSecret, "TOP_SECRET_CREDENTIAL", StandardCharsets.UTF_8);

        // Symlink inside skill directory pointing outside the skill root
        Path skillDir = employeeRoot.resolve("sql-audit");
        Path symlinkFile = skillDir.resolve("references/escape-link.txt");
        Files.createSymbolicLink(symlinkFile, outsideSecret);

        SkillCatalog catalog = SkillCatalog.fromRoots(List.of(
                new SkillCatalog.SkillRoot("builtin", builtinRoot),
                new SkillCatalog.SkillRoot("shared", sharedRoot),
                new SkillCatalog.SkillRoot("employee", employeeRoot)));

        assertEquals(2, catalog.listAll().size());
        assertEquals(1, catalog.listEnabled().size());

        SkillMetadata overridden = catalog.findMetadata("sql-audit").orElseThrow();
        assertEquals("employee", overridden.source());
        assertEquals("2.0.0", overridden.version());

        // Progressive disclosure: prompt index only exposes lightweight metadata, never body instructions
        String promptIndex = catalog.buildPromptIndex();
        assertTrue(promptIndex.contains("sql-audit"));
        assertTrue(promptIndex.contains("Custom SQL migration reviewer"));
        assertTrue(promptIndex.contains("sql, migration"));
        assertFalse(promptIndex.contains("FULL_BODY_STEP_1_CHECK_LOCKS"));
        assertFalse(promptIndex.contains("disabled-skill"));

        // On-demand describeSkill loads full markdown and safe auxiliary list (excluding symlink)
        SkillDocument doc = catalog.describeSkill("sql-audit");
        assertTrue(doc.bodyMarkdown().contains("FULL_BODY_STEP_1_CHECK_LOCKS"));
        assertEquals(List.of("references/checklist.md"), doc.auxiliaryFiles());
        assertEquals(
                "Check online DDL locks first.", catalog.readAuxiliaryFile("sql-audit", "references/checklist.md"));

        // Path traversal & symlink escapes strictly denied
        assertEquals(
                ErrorCode.PATH_TRAVERSAL_DENIED,
                assertThrows(
                                WakerException.class,
                                () -> catalog.readAuxiliaryFile("sql-audit", "../../host-secret.txt"))
                        .errorCode());
        assertEquals(
                ErrorCode.PATH_TRAVERSAL_DENIED,
                assertThrows(WakerException.class, () -> catalog.readAuxiliaryFile("sql-audit", "/etc/passwd"))
                        .errorCode());
        assertEquals(
                ErrorCode.PATH_TRAVERSAL_DENIED,
                assertThrows(
                                WakerException.class,
                                () -> catalog.readAuxiliaryFile("sql-audit", "references/escape-link.txt"))
                        .errorCode());

        // Disabled skill access blocked
        assertEquals(
                ErrorCode.FORBIDDEN,
                assertThrows(WakerException.class, () -> catalog.describeSkill("disabled-skill"))
                        .errorCode());

        // Intent search
        List<SkillCatalog.ScoredSkill> searchResults = catalog.searchByIntent("database migration sql", 3);
        assertEquals(1, searchResults.size());
        assertEquals("sql-audit", searchResults.get(0).metadata().name());

        // AgentScope SkillBox & AgentSkillRepository integration
        AgentSkill agentSkill = catalog.toAgentSkill("sql-audit");
        assertEquals("sql-audit", agentSkill.getName());
        assertTrue(agentSkill.getSkillContent().contains("FULL_BODY_STEP_1_CHECK_LOCKS"));
        assertEquals("Check online DDL locks first.", agentSkill.getResource("references/checklist.md"));

        SkillBox box = new SkillBox(new Toolkit());
        catalog.populateSkillBox(box, List.of("sql-audit"));
        assertTrue(box.exists(agentSkill.getSkillId()));
        assertEquals("sql-audit_employee", agentSkill.getSkillId());

        AgentSkillRepository repo = catalog.asAgentSkillRepository(List.of("sql-audit"));
        assertEquals(List.of("sql-audit"), repo.getAllSkillNames());
        assertNotNull(repo.getSkill("sql-audit"));
        assertFalse(repo.skillExists("disabled-skill"));
    }

    @Test
    void parsesYamlBlockAndMultilineScalarDescriptions() {
        String folded = "---\nname: bootstrap\ndescription: >-\n  Generate a personalized SOUL.md.\n"
                + "  Trigger when: the user wants onboarding.\n\n  Second paragraph.\nversion: 2.0.0\n---\n# Body\n";
        SkillMetadata foldedMeta =
                SkillFrontmatterParser.parse(folded, Path.of("SKILL.md")).metadata();
        assertEquals(
                "Generate a personalized SOUL.md. Trigger when: the user wants onboarding.\nSecond paragraph.",
                foldedMeta.description());
        assertEquals("2.0.0", foldedMeta.version());
        assertFalse(foldedMeta.extraMetadata().containsKey("trigger when"));

        String literal = "---\nname: lit\ndescription: |\n  line one\n  line two\n---\n";
        assertEquals(
                "line one\nline two",
                SkillFrontmatterParser.parse(literal, Path.of("SKILL.md"))
                        .metadata()
                        .description());

        String plain = "---\nname: plain\ndescription: first part\n  continued here\ncategory: ops\n---\n";
        SkillMetadata plainMeta =
                SkillFrontmatterParser.parse(plain, Path.of("SKILL.md")).metadata();
        assertEquals("first part continued here", plainMeta.description());
        assertEquals("ops", plainMeta.category());
    }

    private static void writeSkill(Path root, String dirName, String skillMd, String auxRelative, String auxContent)
            throws IOException {
        Path skillDir = root.resolve(dirName);
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), skillMd, StandardCharsets.UTF_8);
        if (auxRelative != null) {
            Path auxPath = skillDir.resolve(auxRelative);
            Files.createDirectories(auxPath.getParent());
            Files.writeString(auxPath, auxContent, StandardCharsets.UTF_8);
        }
    }
}
