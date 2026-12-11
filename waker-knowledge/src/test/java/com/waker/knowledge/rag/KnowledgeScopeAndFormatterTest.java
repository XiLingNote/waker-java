package com.waker.knowledge.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.knowledge.support.InMemoryProjectRepository;
import com.waker.storage.project.ProjectRecord;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class KnowledgeScopeAndFormatterTest {

    @Test
    void shouldEnforceUserProjectAllowlistAndQueryGuardrails() {
        InMemoryProjectRepository projectRepo = new InMemoryProjectRepository();
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        projectRepo.create(new ProjectRecord("proj-1", "user-1", "Alpha", "desc", "inst", false, true, "{}", now, now));
        projectRepo.create(new ProjectRecord("proj-2", "user-2", "Beta", "desc", "inst", false, true, "{}", now, now));

        KnowledgeScopeValidator validator =
                new KnowledgeScopeValidator(projectRepo, List.of("corpus-a", "corpus-b"), true, 200, 20);

        // Blank userId rejected
        WakerException blankUserEx = assertThrows(
                WakerException.class,
                () -> validator.validate(KnowledgeContracts.KnowledgeQuery.of(
                        "spring boot", 5, KnowledgeContracts.KnowledgeScope.ofUser("  "))));
        assertEquals(ErrorCode.INVALID_ARGUMENT, blankUserEx.errorCode());

        // Cross-user impersonation rejected
        KnowledgeContracts.KnowledgeScope crossUserScope = new KnowledgeContracts.KnowledgeScope(
                "user-2",
                "user-1",
                null,
                null,
                List.of("corpus-a"),
                Map.of(),
                Set.of(),
                KnowledgeContracts.ScopeMode.SELECTED);
        WakerException crossUserEx = assertThrows(
                WakerException.class,
                () -> validator.validate(KnowledgeContracts.KnowledgeQuery.of("design", 5, crossUserScope)));
        assertEquals(ErrorCode.FORBIDDEN, crossUserEx.errorCode());

        // Cross-project access rejected
        KnowledgeContracts.KnowledgeScope crossProjScope =
                KnowledgeContracts.KnowledgeScope.of("user-1", "proj-2", null, List.of("corpus-a"), Set.of());
        WakerException crossProjEx = assertThrows(
                WakerException.class,
                () -> validator.validate(KnowledgeContracts.KnowledgeQuery.of("design", 5, crossProjScope)));
        assertEquals(ErrorCode.FORBIDDEN, crossProjEx.errorCode());

        // Missing project rejected
        KnowledgeContracts.KnowledgeScope missingProjScope =
                KnowledgeContracts.KnowledgeScope.of("user-1", "proj-missing", null, List.of("corpus-a"), Set.of());
        WakerException missingProjEx = assertThrows(
                WakerException.class,
                () -> validator.validate(KnowledgeContracts.KnowledgeQuery.of("design", 5, missingProjScope)));
        assertEquals(ErrorCode.NOT_FOUND, missingProjEx.errorCode());

        // Unauthorized corpus rejected
        KnowledgeContracts.KnowledgeScope badCorpusScope =
                KnowledgeContracts.KnowledgeScope.of("user-1", "proj-1", null, List.of("corpus-secret"), Set.of());
        WakerException badCorpusEx = assertThrows(
                WakerException.class,
                () -> validator.validate(KnowledgeContracts.KnowledgeQuery.of("design", 5, badCorpusScope)));
        assertEquals(ErrorCode.FORBIDDEN, badCorpusEx.errorCode());

        // TopK and query length guardrails
        KnowledgeContracts.KnowledgeScope validScope = KnowledgeContracts.KnowledgeScope.of(
                "user-1", "proj-1", "ws-1", List.of("corpus-a"), Set.of("ragflow"));
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(
                                WakerException.class,
                                () -> validator.validate(KnowledgeContracts.KnowledgeQuery.of("ok", 0, validScope)))
                        .errorCode());
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(
                                WakerException.class,
                                () -> validator.validate(KnowledgeContracts.KnowledgeQuery.of("ok", 21, validScope)))
                        .errorCode());
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(
                                WakerException.class,
                                () -> validator.validate(
                                        KnowledgeContracts.KnowledgeQuery.of("x".repeat(201), 5, validScope)))
                        .errorCode());

        // Valid query passes and normalizes scope
        KnowledgeContracts.KnowledgeQuery validated =
                validator.validate(KnowledgeContracts.KnowledgeQuery.of("  architecture  ", 5, validScope));
        assertEquals("architecture", validated.query());
        assertEquals(List.of("corpus-a"), validated.scope().allowedCorpusIds());
    }

    @Test
    void shouldSanitizeRawScopeStripDisplayAndFilterCrossScopeHits() {
        KnowledgeScopeValidator validator = new KnowledgeScopeValidator();

        KnowledgeScopeValidator.RawKnowledgeScope raw = new KnowledgeScopeValidator.RawKnowledgeScope(
                1,
                "selected",
                List.of(" ds-1 ", "ds-2", "ds-1"),
                List.of(new KnowledgeScopeValidator.DocumentFilter("ds-1", List.of("doc-1", "doc-1", "doc-2"))),
                Map.of("title", "untrusted"),
                List.of("untrusted"),
                List.of("untrusted"));

        KnowledgeContracts.KnowledgeScope scope =
                validator.validateAndSanitizeRaw("user-1", "user-1", "proj-1", "ws-1", raw);
        assertEquals(KnowledgeContracts.ScopeMode.SELECTED, scope.mode());
        assertEquals(List.of("ds-1", "ds-2"), scope.allowedCorpusIds());
        assertEquals(List.of("doc-1", "doc-2"), scope.documentFiltersByCorpus().get("ds-1"));

        // Over dataset count limit (> 100) rejected
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add("ds-" + i);
        }
        KnowledgeScopeValidator.RawKnowledgeScope overLimit =
                new KnowledgeScopeValidator.RawKnowledgeScope(1, "selected", tooMany, null, null, null, null);
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(
                                WakerException.class,
                                () -> validator.validateAndSanitizeRaw("user-1", "user-1", null, null, overLimit))
                        .errorCode());

        // Post-retrieval defensive cross-scope filter
        List<KnowledgeContracts.RetrievalHit> rawHits = List.of(
                new KnowledgeContracts.RetrievalHit(
                        "h1",
                        KnowledgeContracts.ProviderType.RAGFLOW,
                        "ragflow",
                        "ds-1",
                        "doc-1",
                        "Allowed",
                        null,
                        "valid hit",
                        0.9,
                        Map.of("user_id", "user-1", "project_id", "proj-1")),
                new KnowledgeContracts.RetrievalHit(
                        "h2",
                        KnowledgeContracts.ProviderType.RAGFLOW,
                        "ragflow",
                        "ds-1",
                        "doc-1",
                        "Leaked user",
                        null,
                        "bad hit",
                        0.99,
                        Map.of("user_id", "user-other")),
                new KnowledgeContracts.RetrievalHit(
                        "h3",
                        KnowledgeContracts.ProviderType.RAGFLOW,
                        "ragflow",
                        "ds-1",
                        "doc-999",
                        "Unfiltered doc",
                        null,
                        "not in doc filter",
                        0.95,
                        Map.of()));

        List<KnowledgeContracts.RetrievalHit> filtered = validator.filterAuthorizedHits(rawHits, scope);
        assertEquals(1, filtered.size());
        assertEquals("h1", filtered.get(0).sourceId());
    }

    @Test
    void shouldRedactSensitivePatternsAndTruncateSafelyAtCharacterAndUtf8Boundaries() {
        String privateIp = "192.168." + "10.25:8080";
        String secretKey = "sk-live-secret99999999";
        String email = "alice.engineer@corp.example";
        String hostPath = "/home/devuser/workspace/.env";
        String uriWithCreds = "https://service:superpass@docs.example.com/api?api_key=mysecret123";

        KnowledgeContracts.RetrievalHit hit1 = new KnowledgeContracts.RetrievalHit(
                "s1",
                KnowledgeContracts.ProviderType.RAGFLOW,
                "ragflow",
                "ds-1",
                "doc-1",
                "Report from " + email + " at " + hostPath,
                uriWithCreds,
                "Connect to " + privateIp + " using " + secretKey + " and Bearer abcdefgh123456. "
                        + "Public docs at https://docs.example.com/guide/home remain intact. "
                        + "中文与表情符号边界测试🚀🔥✨"
                        + "A".repeat(400),
                0.95,
                Map.of());

        KnowledgeContracts.RetrievalHit hit2 = new KnowledgeContracts.RetrievalHit(
                "s2",
                KnowledgeContracts.ProviderType.LIGHTRAG,
                "lightrag",
                "ds-2",
                "doc-2",
                "Second Hit",
                "file:///Users/admin/secret.txt",
                "Second chunk content " + "B".repeat(400),
                0.85,
                Map.of());

        KnowledgeSourceFormatter formatter =
                new KnowledgeSourceFormatter(180, 260, 120, List.of("custom-secret-value"));
        KnowledgeSourceFormatter.FormattedKnowledge formatted = formatter.format(List.of(hit1, hit2));

        assertTrue(formatted.truncated());
        assertTrue(formatted.llmText().length() <= 260);
        assertFalse(formatted.llmText().contains(privateIp));
        assertFalse(formatted.llmText().contains(secretKey));
        assertFalse(formatted.llmText().contains(email));
        assertFalse(formatted.llmText().contains(hostPath));
        assertFalse(formatted.llmText().contains("superpass"));
        assertFalse(formatted.llmText().contains("mysecret123"));
        assertTrue(formatted.llmText().contains("[REDACTED_IP]"));
        assertTrue(formatted.llmText().contains("[REDACTED_EMAIL]"));
        assertTrue(formatted.llmText().contains("[REDACTED_PATH]"));
        assertTrue(formatted.llmText().contains("[REDACTED]"));
        assertTrue(formatted.llmText().contains("https://[REDACTED]@docs.example.com/api?api_key=[REDACTED]"));
        assertTrue(formatted.llmText().contains("https://docs.example.com/guide/home"));

        // Verify source artifacts are also redacted
        KnowledgeContracts.KnowledgeSource firstSource =
                formatted.sourceArtifact().get(0);
        assertFalse(firstSource.title().contains(email));
        assertFalse(firstSource.sourceUri().contains("superpass"));

        // Surrogate-pair boundary safety check
        String emojiText = "Hello" + "\uD83D\uDE80".repeat(5); // 5 + 10 chars
        String truncated = KnowledgeSourceFormatter.truncateSafe(emojiText, 8, "..");
        assertTrue(truncated.length() <= 8);
        assertNoUnpairedSurrogates(truncated);

        // UTF-8 byte boundary safety check
        String utf8Text = "中文🚀测试边界";
        String utf8Truncated = KnowledgeSourceFormatter.truncateUtf8BytesSafe(utf8Text, 12, "...");
        assertTrue(utf8Truncated.getBytes(StandardCharsets.UTF_8).length <= 12);
        assertNoUnpairedSurrogates(utf8Truncated);

        // Source forwarding deduplicates and reindexes cleanly
        List<KnowledgeContracts.KnowledgeSource> merged = KnowledgeSourceFormatter.forwardSources(
                List.of(firstSource),
                List.of(
                        firstSource,
                        new KnowledgeContracts.KnowledgeSource(
                                "[9]",
                                KnowledgeContracts.ProviderType.PROJECT_DOCUMENT,
                                "project_document",
                                "proj-1",
                                "doc-9",
                                "Project Spec",
                                "project://proj-1/documents/doc-9",
                                0.88,
                                "Spec summary")));
        assertEquals(2, merged.size());
        assertEquals("[1]", merged.get(0).citation());
        assertEquals("[2]", merged.get(1).citation());
    }

    private static void assertNoUnpairedSurrogates(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                assertTrue(i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1)));
                i++;
            } else {
                assertFalse(Character.isLowSurrogate(ch));
            }
        }
    }
}
