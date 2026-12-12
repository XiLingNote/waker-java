package com.waker.knowledge.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.trace.TraceContext;
import com.waker.knowledge.support.InMemoryProjectRepository;
import com.waker.storage.memory.MemoryRecord;
import com.waker.storage.memory.MemoryRepository;
import com.waker.storage.project.ProjectRecord;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class DeerMemServiceTest {

    @Test
    void shouldFilterGreetingsLogsSecretsAndExtractStructuredFactsWithRepairRetry() {
        List<MemoryMessageFilter.MemoryMessage> noisy = List.of(
                MemoryMessageFilter.MemoryMessage.system("System prompt instructions"),
                MemoryMessageFilter.MemoryMessage.tool("Raw tool output"),
                MemoryMessageFilter.MemoryMessage.user("你好"),
                MemoryMessageFilter.MemoryMessage.user("ok!"),
                MemoryMessageFilter.MemoryMessage.user("Thanks"),
                MemoryMessageFilter.MemoryMessage.user("[HIDDEN] internal debug flag"),
                MemoryMessageFilter.MemoryMessage.user("Exception in thread \"main\" java.lang.RuntimeException\n"
                        + "\tat com.waker.App.run(App.java:10)\n"
                        + "\tat com.waker.App.main(App.java:5)\n"
                        + "\tat com.waker.Boot.start(Boot.java:20)\n"
                        + "\tat com.waker.Main.entry(Main.java:1)"),
                MemoryMessageFilter.MemoryMessage.user("My OpenAI key is sk-live-secret123456789"),
                MemoryMessageFilter.MemoryMessage.user(
                        "Connect via jdbc:postgresql://admin:secretpass@db.local:5432/waker"),
                MemoryMessageFilter.MemoryMessage.user("Z".repeat(4500)),
                MemoryMessageFilter.MemoryMessage.user("不对，以后请全程使用简体中文回复，并且遵循 Spotless 格式规范"),
                MemoryMessageFilter.MemoryMessage.assistant("好的，已记住。"));

        List<MemoryMessageFilter.MemoryMessage> filtered = MemoryMessageFilter.filterMessagesForMemory(noisy);
        assertEquals(1, filtered.size());
        assertTrue(filtered.get(0).content().contains("简体中文"));

        // Deterministic rule extractor
        MemoryExtractor ruleExtractor = new MemoryExtractor();
        List<MemoryExtractor.ExtractedFact> ruleFacts = ruleExtractor.extract(noisy);
        assertEquals(1, ruleFacts.size());
        assertEquals(MemoryExtractor.FactCategory.CORRECTION, ruleFacts.get(0).category());
        assertTrue(ruleFacts.get(0).correctionBoost() > 0.0);
        assertEquals(60.0, ruleFacts.get(0).halfLifeDays());

        // LLM extractor with malformed JSON repair retry
        AtomicInteger attempts = new AtomicInteger(0);
        MemoryExtractor.FactExtractionModel repairingModel = (sys, transcript) -> {
            if (attempts.incrementAndGet() == 1) {
                return "not-valid-json";
            }
            return """
                    ```json
                    [
                      {"fact": "Always respond in Simplified Chinese", "category": "CORRECTION", "confidence": 0.95, "halfLifeDays": 60.0},
                      {"fact": "Prefer Spotless Palantir code formatting", "category": "PREFERENCE", "confidence": 0.85}
                    ]
                    ```
                    """;
        };
        MemoryExtractor llmExtractor = new MemoryExtractor(repairingModel);
        List<MemoryExtractor.ExtractedFact> llmFacts = llmExtractor.extract(noisy);
        assertEquals(2, attempts.get());
        assertEquals(2, llmFacts.size());
        assertEquals(MemoryExtractor.FactCategory.CORRECTION, llmFacts.get(0).category());
        assertEquals(MemoryExtractor.FactCategory.PREFERENCE, llmFacts.get(1).category());
        assertTrue(llmFacts.get(0).correctionBoost() > 0.0);
    }

    @Test
    void shouldScoreHalfLifeDecayAndEvictLowestScoringStaleFacts() {
        Instant t0 = Instant.parse("2026-12-01T00:00:00Z");
        Instant t30 = t0.plus(30, ChronoUnit.DAYS);

        MemoryRecord freshHigh = new MemoryRecord(
                "m-fresh", "u1", "default", null, "global", "Fresh fact", 0.9, 0.2, 30.0, t30, "{}", t0, t30);
        MemoryRecord halfLifeOne = new MemoryRecord(
                "m-half", "u1", "default", null, "global", "30d old fact", 0.8, 0.0, 30.0, t0, "{}", t0, t0);
        MemoryRecord staleOld = new MemoryRecord(
                "m-stale",
                "u1",
                "default",
                null,
                "global",
                "90d old fact",
                0.7,
                0.0,
                15.0,
                t0.minus(60, ChronoUnit.DAYS),
                "{}",
                t0,
                t0);

        // Exact half-life formula check: (0.8 + 0.0) * exp(-ln(2) * 30 / 30) = 0.4
        assertEquals(0.4, FactEvictionScorer.score(halfLifeOne, t30), 1e-6);
        assertEquals(1.1, FactEvictionScorer.score(freshHigh, t30), 1e-6);

        List<String> evictIds = FactEvictionScorer.selectEvictionIds(List.of(freshHigh, halfLifeOne, staleOld), 2, t30);
        assertEquals(List.of("m-stale"), evictIds);
    }

    @Test
    void shouldSupportAgentIsolationCorrectionTouchRenewalEvictionAndProjectPromotion() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        InMemoryMemoryRepository memoryRepo = new InMemoryMemoryRepository();
        InMemoryProjectRepository projectRepo = new InMemoryProjectRepository();
        Instant init = clock.instant();
        projectRepo.create(
                new ProjectRecord("proj-enabled", "u1", "Enabled Proj", "", "", false, true, "{}", init, init));
        projectRepo.create(
                new ProjectRecord("proj-disabled", "u1", "Disabled Proj", "", "", false, false, "{}", init, init));
        projectRepo.create(new ProjectRecord("proj-other", "u2", "User2 Proj", "", "", false, true, "{}", init, init));

        try (DeerMemService service =
                new DeerMemService(memoryRepo, projectRepo, new MemoryExtractor(), 2, 30.0, 2, 0.80, 0.35, clock)) {

            // Agent isolation for global memories
            MemoryRecord devFact =
                    service.addGlobalMemory("u1", "CodeReviewer", "Always run spotless check", 0.85, 0.0);
            service.addGlobalMemory("u1", "Researcher", "Cite primary architecture docs", 0.85, 0.0);
            assertEquals(1, service.listGlobalMemories("u1", "codereviewer").size());
            assertEquals(1, service.listGlobalMemories("u1", "researcher").size());

            // Correction increases correctionBoost, updates factText, and renews lastAccessedAt
            clock.advanceDays(10);
            MemoryRecord corrected =
                    service.correctMemory("u1", devFact.id(), "Always run spotless:check and unit tests", 0.40);
            assertTrue(corrected.correctionBoost() >= 0.40);
            assertEquals("Always run spotless:check and unit tests", corrected.factText());
            assertEquals(clock.instant(), corrected.lastAccessedAt());

            // Low confidence unverified memory cannot be promoted directly until verified/accessed
            MemoryRecord lowConf = service.addGlobalMemory("u1", "CodeReviewer", "Tentative preference", 0.50, 0.0);
            assertEquals(
                    ErrorCode.CONFLICT,
                    assertThrows(
                                    WakerException.class,
                                    () -> service.promoteToProjectMemory("u1", lowConf.id(), "proj-enabled"))
                            .errorCode());

            // Touching access renews timestamp and qualifies frequent memory for ProjectMemory promotion
            clock.advanceDays(5);
            MemoryRecord touched = service.touchAccessed("u1", lowConf.id());
            assertEquals(clock.instant(), touched.lastAccessedAt());

            MemoryRecord promoted = service.promoteToProjectMemory("u1", lowConf.id(), "proj-enabled");
            assertEquals("project", promoted.scope());
            assertEquals("proj-enabled", promoted.projectId());
            assertTrue(promoted.metadataJson().contains("promoted_from_memory_id"));

            // Memory-disabled project & cross-user project reject writes and promotions
            assertEquals(
                    ErrorCode.FORBIDDEN,
                    assertThrows(
                                    WakerException.class,
                                    () -> service.promoteToProjectMemory("u1", corrected.id(), "proj-disabled"))
                            .errorCode());
            assertEquals(
                    ErrorCode.FORBIDDEN,
                    assertThrows(
                                    WakerException.class,
                                    () -> service.addProjectMemory("u1", "proj-disabled", "Should fail", 0.9, 0.0))
                            .errorCode());
            assertEquals(
                    ErrorCode.FORBIDDEN,
                    assertThrows(
                                    WakerException.class,
                                    () -> service.promoteToProjectMemory("u1", corrected.id(), "proj-other"))
                            .errorCode());

            // Capacity eviction (maxFactsPerScope = 2): advance time, renew corrected, add 3rd -> unrenewed lowConf
            // evicted
            clock.advanceDays(25);
            service.touchAccessed("u1", corrected.id()); // renewed at day 40
            service.addGlobalMemory("u1", "CodeReviewer", "Brand new architecture constraint", 0.92, 0.1);

            List<MemoryRecord> remaining = service.listGlobalMemories("u1", "CodeReviewer");
            assertEquals(2, remaining.size());
            assertTrue(remaining.stream().anyMatch(r -> r.id().equals(corrected.id())));
            assertTrue(remaining.stream().noneMatch(r -> r.id().equals(lowConf.id())));

            // Markdown prompt block renders both global and project memory and renews access
            String md = service.renderMarkdownBlock("u1", "CodeReviewer", "proj-enabled", 10);
            assertTrue(md.contains("### Global Preferences & Facts"));
            assertTrue(md.contains("### Project Memory"));
            assertTrue(md.contains("Tentative preference"));
        }
    }

    @Test
    void shouldPropagateTraceContextInAsyncExtractionAndSupportMockedMemoryRepository() throws Exception {
        // 1. Virtual-thread async extraction with TraceContext propagation
        InMemoryMemoryRepository inMemoryRepo = new InMemoryMemoryRepository();
        try (DeerMemService asyncService = new DeerMemService(inMemoryRepo, new MemoryExtractor())) {
            TraceContext trace = new TraceContext("trace-s07-async", "u1", "thread-1", "run-1");
            List<MemoryRecord> saved;
            try (TraceContext.Scope ignored = trace.openScope()) {
                saved = asyncService
                        .extractAsync(
                                "u1",
                                "planner",
                                null,
                                List.of(MemoryMessageFilter.MemoryMessage.user("我偏好使用 Java 21 虚拟线程并发模型")))
                        .get();
            }
            assertEquals(1, saved.size());
            assertEquals("global", saved.get(0).scope());
            assertEquals("planner", saved.get(0).agentName());
        }

        // 2. Mocked MemoryRepository interaction verification
        MemoryRepository mockRepo = mock(MemoryRepository.class);
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        MemoryRecord existing = new MemoryRecord(
                "mock-id-1", "u1", "default", null, "global", "Old fact", 0.7, 0.0, 30.0, now, "{}", now, now);
        when(mockRepo.findById("mock-id-1")).thenReturn(Optional.of(existing));
        when(mockRepo.listGlobal("u1", "default")).thenReturn(List.of(existing));
        when(mockRepo.updateFact(eq("mock-id-1"), eq("u1"), any(), anyDouble(), anyDouble()))
                .thenReturn(1);
        when(mockRepo.touchAccessed(eq("mock-id-1"), any())).thenReturn(1);

        try (DeerMemService mockBackedService = new DeerMemService(mockRepo, new MemoryExtractor())) {
            mockBackedService.correctMemory("u1", "mock-id-1", "Corrected fact", 0.35);
            verify(mockRepo).updateFact(eq("mock-id-1"), eq("u1"), eq("Corrected fact"), anyDouble(), eq(0.35));
            verify(mockRepo, atLeastOnce()).touchAccessed(eq("mock-id-1"), any());

            List<MemoryRecord> searched = mockBackedService.searchGlobalMemories("u1", "default", "Old", 5, true);
            assertEquals(1, searched.size());
            verify(mockRepo, atLeastOnce()).listGlobal("u1", "default");
        }
    }

    @Test
    void shouldExportImportMergeReplaceValidateAndClearGlobalMemories() {
        InMemoryMemoryRepository repo = new InMemoryMemoryRepository();
        try (DeerMemService service = new DeerMemService(repo, new MemoryExtractor())) {
            service.addGlobalMemory("u1", "default", "Prefer concise Chinese output", 0.90, 0.0);
            service.addGlobalMemory("u1", "coder", "Use Java 21 virtual threads", 0.85, 0.1);
            service.addGlobalMemory("u2", "default", "Other user isolated memory", 0.90, 0.0);

            List<MemoryRecord> exported = service.exportGlobalMemories("u1", null);
            assertEquals(2, exported.size());
            assertEquals(1, service.exportGlobalMemories("u1", "coder").size());

            // Invalid import (secret or too long) must fail BEFORE replace clears existing items
            assertThrows(
                    WakerException.class,
                    () -> service.importGlobalMemories(
                            "u1",
                            "replace",
                            null,
                            List.of(new DeerMemService.ImportMemoryItem(
                                    "default", "My secret key is sk-live-secret987654321", 0.9, 0.0, 30.0, null))));
            assertThrows(
                    WakerException.class,
                    () -> service.importGlobalMemories(
                            "u1",
                            "replace",
                            null,
                            List.of(new DeerMemService.ImportMemoryItem(
                                    "default",
                                    "x".repeat(DeerMemService.MAX_FACT_TEXT_LENGTH + 1),
                                    0.9,
                                    0.0,
                                    30.0,
                                    null))));
            assertEquals(2, service.exportGlobalMemories("u1", null).size());

            // Merge import adds new item while keeping existing
            DeerMemService.ImportMemoryResult merged = service.importGlobalMemories(
                    "u1",
                    "merge",
                    null,
                    List.of(new DeerMemService.ImportMemoryItem(
                            "analyst", "Summarize with KPI tables", 0.88, 0.0, 45.0, null)));
            assertEquals("merge", merged.mode());
            assertEquals(0, merged.deletedCount());
            assertEquals(1, merged.importedCount());
            assertEquals(3, merged.totalCount());

            // Replace import clears previous u1 global memories but preserves u2
            DeerMemService.ImportMemoryResult replaced = service.importGlobalMemories(
                    "u1",
                    "replace",
                    null,
                    List.of(
                            new DeerMemService.ImportMemoryItem("default", "Imported fact A", 0.92, 0.2, 60.0, null),
                            new DeerMemService.ImportMemoryItem("coder", "Imported fact B", 0.80, 0.0, 30.0, null)));
            assertEquals("replace", replaced.mode());
            assertEquals(3, replaced.deletedCount());
            assertEquals(2, replaced.importedCount());
            assertEquals(2, replaced.totalCount());
            assertEquals(1, service.exportGlobalMemories("u2", null).size());

            // Clear all global memories for u1
            int cleared = service.clearGlobalMemories("u1", null);
            assertEquals(2, cleared);
            assertEquals(0, service.exportGlobalMemories("u1", null).size());
            assertEquals(1, service.exportGlobalMemories("u2", null).size());
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advanceDays(long days) {
            current.updateAndGet(t -> t.plus(days, ChronoUnit.DAYS));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
