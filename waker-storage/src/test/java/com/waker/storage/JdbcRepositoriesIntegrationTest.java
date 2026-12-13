package com.waker.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.storage.approval.JdbcToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.dws.DwsAutoReplyLogRecord;
import com.waker.storage.dws.DwsAutoReplySettingsRecord;
import com.waker.storage.dws.JdbcDwsAutoReplyLogRepository;
import com.waker.storage.dws.JdbcDwsAutoReplySettingsRepository;
import com.waker.storage.employee.DigitalEmployeeRecord;
import com.waker.storage.employee.JdbcDigitalEmployeeRepository;
import com.waker.storage.lark.JdbcLarkAutoReplyLogRepository;
import com.waker.storage.lark.JdbcLarkAutoReplySettingsRepository;
import com.waker.storage.lark.LarkAutoReplyLogRecord;
import com.waker.storage.lark.LarkAutoReplySettingsRecord;
import com.waker.storage.memory.JdbcMemoryRepository;
import com.waker.storage.memory.MemoryRecord;
import com.waker.storage.project.JdbcProjectDocumentRepository;
import com.waker.storage.project.JdbcProjectRepository;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.signal.JdbcProactiveDigestRepository;
import com.waker.storage.signal.JdbcSignalEventRepository;
import com.waker.storage.signal.JdbcSignalSourceRepository;
import com.waker.storage.signal.ProactiveDigestRecord;
import com.waker.storage.signal.SignalEventRecord;
import com.waker.storage.signal.SignalSourceRecord;
import com.waker.storage.thread.JdbcThreadMetaRepository;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.user.JdbcPatRepository;
import com.waker.storage.user.JdbcUserRepository;
import com.waker.storage.user.PatRecord;
import com.waker.storage.user.UserRecord;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class JdbcRepositoriesIntegrationTest {

    private JdbcTemplate jdbcTemplate;
    private JdbcUserRepository userRepository;
    private JdbcPatRepository patRepository;
    private JdbcDigitalEmployeeRepository employeeRepository;
    private JdbcProjectRepository projectRepository;
    private JdbcProjectDocumentRepository documentRepository;
    private JdbcMemoryRepository memoryRepository;
    private JdbcThreadMetaRepository threadMetaRepository;
    private JdbcSignalSourceRepository signalSourceRepository;
    private JdbcSignalEventRepository signalEventRepository;
    private JdbcProactiveDigestRepository digestRepository;
    private JdbcToolApprovalRepository approvalRepository;

    @BeforeEach
    void setUp() {
        String dbName = "waker_repo_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbcTemplate = new JdbcTemplate(dataSource);
        userRepository = new JdbcUserRepository(jdbcTemplate);
        patRepository = new JdbcPatRepository(jdbcTemplate);
        employeeRepository = new JdbcDigitalEmployeeRepository(jdbcTemplate);
        projectRepository = new JdbcProjectRepository(jdbcTemplate);
        documentRepository = new JdbcProjectDocumentRepository(jdbcTemplate);
        memoryRepository = new JdbcMemoryRepository(jdbcTemplate);
        threadMetaRepository = new JdbcThreadMetaRepository(jdbcTemplate);
        signalSourceRepository = new JdbcSignalSourceRepository(jdbcTemplate);
        signalEventRepository = new JdbcSignalEventRepository(jdbcTemplate);
        digestRepository = new JdbcProactiveDigestRepository(jdbcTemplate);
        approvalRepository = new JdbcToolApprovalRepository(jdbcTemplate);
    }

    @Test
    void supportsUserAndPatCrudWithConflictTranslation() {
        Instant t1 = Instant.parse("2026-12-11T10:00:00Z");
        UserRecord admin = new UserRecord("u-1", "admin", "admin@local", "hash1", "admin", true, 1, "{}", t1, t1);
        userRepository.create(admin);
        assertEquals(1, userRepository.countAll());
        assertEquals(1, userRepository.countActiveAdmins());
        assertTrue(userRepository.findByUsername("admin").isPresent());
        assertTrue(userRepository.findByEmail("admin@local").isPresent());

        WakerException conflict = assertThrows(WakerException.class, () -> userRepository.create(admin));
        assertEquals(ErrorCode.CONFLICT.code(), conflict.code());

        assertEquals(1, userRepository.updatePasswordAndBumpTokenVersion("u-1", "hash2"));
        assertEquals(2, userRepository.findById("u-1").orElseThrow().tokenVersion());
        assertEquals("hash2", userRepository.findById("u-1").orElseThrow().passwordHash());
        assertEquals(1, userRepository.bumpTokenVersion("u-1"));
        assertEquals(3, userRepository.findById("u-1").orElseThrow().tokenVersion());
        assertEquals(1, userRepository.listAll().size());
        assertEquals(1, userRepository.setActive("u-1", false));
        assertFalse(userRepository.findById("u-1").orElseThrow().active());
        assertEquals(0, userRepository.countActiveAdmins());
        assertEquals(1, userRepository.setActive("u-1", true));
        assertTrue(userRepository.findById("u-1").orElseThrow().active());
        assertEquals(1, userRepository.countActiveAdmins());
        assertEquals(0, userRepository.setActive("missing", false));

        assertEquals("{}", userRepository.findPreferencesJson("u-1").orElseThrow());
        assertEquals(
                1,
                userRepository.updatePreferencesJson(
                        "u-1", "{\"mode\":\"ultra\",\"workspace_mode\":\"research\",\"reasoning_effort\":\"high\"}"));
        assertEquals(
                "{\"mode\":\"ultra\",\"workspace_mode\":\"research\",\"reasoning_effort\":\"high\"}",
                userRepository.findPreferencesJson("u-1").orElseThrow());
        assertEquals(0, userRepository.updatePreferencesJson("missing", "{}"));
        assertTrue(userRepository.findPreferencesJson("missing").isEmpty());

        PatRecord pat = new PatRecord(
                "p-1", "u-1", "ci-bot", "wkp_1234", "digest-abc", "[\"runs:write\"]", null, null, null, t1, t1);
        patRepository.create(pat);
        assertThrows(WakerException.class, () -> patRepository.create(pat));
        assertEquals(1, patRepository.listByUser("u-1").size());
        assertEquals(1, patRepository.touchLastUsed("p-1"));
        assertNotNull(patRepository.findByDigest("digest-abc").orElseThrow().lastUsedAt());
        assertEquals(0, patRepository.revoke("p-1", "wrong-user"));
        assertEquals(1, patRepository.revoke("p-1", "u-1"));
        assertTrue(patRepository.findByDigest("digest-abc").orElseThrow().isRevoked());
    }

    @Test
    void supportsDigitalEmployeeCrudUpsertAndDefaultLookup() {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        DigitalEmployeeRecord emp1 = new DigitalEmployeeRecord(
                "general-assistant",
                "EMP-001",
                "General Assistant",
                "Generalist",
                "Platform",
                "Be concise",
                "gemini-3.5-flash-lite",
                "[\"writing\"]",
                "[\"web\"]",
                "[\"shell\"]",
                null,
                12,
                true,
                true,
                "{}",
                now,
                now);
        employeeRepository.create(emp1);
        assertEquals(1, employeeRepository.countAll());
        assertEquals(
                "general-assistant",
                employeeRepository.findDefault().orElseThrow().employeeId());
        assertTrue(employeeRepository.findByEmployeeNo("EMP-001").isPresent());

        // Upsert existing employee updates name & model cleanly
        DigitalEmployeeRecord updatedEmp1 = new DigitalEmployeeRecord(
                "general-assistant",
                "EMP-001",
                "General Assistant v2",
                "Senior Generalist",
                "Platform",
                "Be ultra concise",
                "gemini-3.5-pro",
                "[\"writing\",\"summary\"]",
                "[\"web\",\"filesystem\"]",
                "[\"shell\"]",
                "employees/general-assistant",
                16,
                true,
                true,
                "{\"tier\":\"gold\"}",
                now,
                now);
        employeeRepository.upsert(updatedEmp1);
        DigitalEmployeeRecord loaded =
                employeeRepository.findById("general-assistant").orElseThrow();
        assertEquals("General Assistant v2", loaded.name());
        assertEquals("gemini-3.5-pro", loaded.model());
        assertEquals(16, loaded.maxSteps());

        // Disable and delete
        assertEquals(1, employeeRepository.updateEnabled("general-assistant", false));
        assertTrue(employeeRepository.listEnabled().isEmpty());
        assertEquals(1, employeeRepository.deleteById("general-assistant"));
        assertEquals(0, employeeRepository.countAll());
    }

    @Test
    void supportsProjectsDocumentsTrashMemoriesAndThreads() {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        userRepository.create(new UserRecord("u-1", "alice", "alice@local", "h", "user", true, 1, "{}", now, now));

        ProjectRecord proj = new ProjectRecord("proj-1", "u-1", "Alpha", "desc", "inst", false, true, "{}", now, now);
        projectRepository.create(proj);
        assertEquals(1, projectRepository.listByUser("u-1", false).size());
        assertEquals(1, projectRepository.updateMemoryEnabled("proj-1", "u-1", false));
        assertFalse(
                projectRepository.findByIdAndUser("proj-1", "u-1").orElseThrow().memoryEnabled());
        assertEquals(1, projectRepository.updateArchived("proj-1", "u-1", true));
        assertEquals(1, projectRepository.listByUser("u-1", true).size());

        // Documents & Trash lifecycle
        ProjectDocumentRecord doc = new ProjectDocumentRecord(
                "doc-1",
                "proj-1",
                "u-1",
                "spec.md",
                1024L,
                "sha256-xyz",
                "text/markdown",
                "blobs/sha256-xyz",
                "md/doc-1.md",
                null,
                null,
                "upload",
                "spec.md",
                null,
                null,
                null,
                now,
                now);
        documentRepository.create(doc);
        assertEquals(1, documentRepository.countActiveByProject("proj-1", "u-1"));
        assertTrue(documentRepository
                .findActiveByProjectAndSha256("proj-1", "u-1", "sha256-xyz")
                .isPresent());
        assertEquals(1, documentRepository.updateSummary("doc-1", "Architecture spec"));
        assertEquals(1, documentRepository.moveToTrash("doc-1", "proj-1", "u-1", "Alpha"));
        assertEquals(0, documentRepository.countActiveByProject("proj-1", "u-1"));
        assertEquals(1, documentRepository.countTrashedByUser("u-1"));
        assertEquals(1, documentRepository.restoreFromTrash("doc-1", "u-1", "proj-1"));
        assertEquals(1, documentRepository.countActiveByProject("proj-1", "u-1"));
        assertEquals(1L, documentRepository.countReferencesToStoredPath("blobs/sha256-xyz"));

        // Long-term memories
        MemoryRecord globalMem = new MemoryRecord(
                "mem-1",
                "u-1",
                "general-assistant",
                null,
                "global",
                "Prefers Chinese",
                0.9,
                0.1,
                30.0,
                now,
                "{}",
                now,
                now);
        MemoryRecord projectMem = new MemoryRecord(
                "mem-2",
                "u-1",
                "general-assistant",
                "proj-1",
                "project",
                "Uses JDK 21",
                0.95,
                0.0,
                45.0,
                now,
                "{}",
                now,
                now);
        memoryRepository.create(globalMem);
        memoryRepository.create(projectMem);
        assertEquals(1, memoryRepository.listGlobal("u-1", "general-assistant").size());
        assertEquals(1, memoryRepository.listByProject("u-1", "proj-1").size());
        assertEquals(1, memoryRepository.updateFact("mem-1", "u-1", "Prefers Simplified Chinese", 0.98, 0.2));
        assertEquals(1, memoryRepository.touchAccessed("mem-1", now.plusSeconds(60)));
        assertEquals(1, memoryRepository.deleteByIds(List.of("mem-2")));
        assertTrue(memoryRepository.listByProject("u-1", "proj-1").isEmpty());

        // Thread metadata
        ThreadMetaRecord thread = new ThreadMetaRecord(
                "th-1", "u-1", "proj-1", "Initial Chat", "general-assistant", "idle", 0L, "{}", "{}", null, now, now);
        threadMetaRepository.create(thread);
        assertEquals(1, threadMetaRepository.incrementMessageSeq("th-1", 2));
        assertEquals(1, threadMetaRepository.updateTitle("th-1", "u-1", "Renamed Chat"));
        assertEquals(1, threadMetaRepository.updateStatus("th-1", "running"));
        assertEquals(
                1,
                threadMetaRepository.updateMetadata(
                        "th-1",
                        "u-1",
                        "Deep Research Notes",
                        "research-analyst",
                        "proj-1",
                        "{\"employee_id\":\"research-analyst\",\"last_message_preview\":\"Q4 architecture benchmark\"}"));
        ThreadMetaRecord loadedThread =
                threadMetaRepository.findByIdAndUser("th-1", "u-1").orElseThrow();
        assertEquals(2L, loadedThread.messageSeq());
        assertEquals("Deep Research Notes", loadedThread.title());
        assertEquals("research-analyst", loadedThread.agentName());
        assertEquals("running", loadedThread.status());
        assertEquals(
                1,
                threadMetaRepository
                        .listByUserFiltered("u-1", "proj-1", "architecture", 20, 0)
                        .size());
        assertEquals(
                0,
                threadMetaRepository
                        .listByUserFiltered("u-1", "proj-1", "nonexistent", 20, 0)
                        .size());

        // Goal persistence + pinned/archived filtering in JDBC
        assertEquals(
                1,
                threadMetaRepository.updateGoalState(
                        "th-1", "u-1", "{\"active\":true,\"objective\":\"Finish JDBC verification\"}"));
        assertEquals(
                "Finish JDBC verification",
                com.waker.storage.thread.ThreadMetaJsonHelper.extractActiveGoalObjective(threadMetaRepository
                                .findByIdAndUser("th-1", "u-1")
                                .orElseThrow()
                                .goalStateJson())
                        .orElse(""));
        threadMetaRepository.create(new ThreadMetaRecord(
                "th-2",
                "u-1",
                "proj-1",
                "Pinned Thread",
                "general-assistant",
                "idle",
                0L,
                "{}",
                "{\"pinned\":true}",
                null,
                now.minusSeconds(100),
                now.minusSeconds(100)));
        threadMetaRepository.create(new ThreadMetaRecord(
                "th-3",
                "u-1",
                "proj-1",
                "Archived Thread",
                "general-assistant",
                "idle",
                0L,
                "{}",
                "{\"archived\":true}",
                null,
                now.plusSeconds(10),
                now.plusSeconds(10)));
        List<ThreadMetaRecord> activeList =
                threadMetaRepository.listByUserFiltered("u-1", "proj-1", null, false, false, 20, 0);
        assertEquals(2, activeList.size());
        assertEquals("th-2", activeList.get(0).threadId());
        assertEquals("th-1", activeList.get(1).threadId());
        assertEquals(
                3,
                threadMetaRepository
                        .listByUserFiltered("u-1", "proj-1", null, true, false, 20, 0)
                        .size());
        List<ThreadMetaRecord> archivedOnlyList =
                threadMetaRepository.listByUserFiltered("u-1", "proj-1", null, false, true, 20, 0);
        assertEquals(1, archivedOnlyList.size());
        assertEquals("th-3", archivedOnlyList.get(0).threadId());

        assertEquals(1, threadMetaRepository.softDelete("th-1", "u-1"));
        assertEquals(1, threadMetaRepository.softDelete("th-2", "u-1"));
        assertEquals(1, threadMetaRepository.softDelete("th-3", "u-1"));
        assertTrue(threadMetaRepository.findById("th-1").isEmpty());
        assertTrue(threadMetaRepository
                .listByUserFiltered("u-1", null, null, 20, 0)
                .isEmpty());
    }

    @Test
    void supportsProactiveSignalsDeduplicationDigestsAndToolApprovals() {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        userRepository.create(new UserRecord("u-1", "ops", "ops@local", "h", "admin", true, 1, "{}", now, now));
        projectRepository.create(new ProjectRecord("proj-ops", "u-1", "SRE", "", "", false, true, "{}", now, now));

        SignalSourceRecord src = new SignalSourceRecord(
                "src-1",
                "u-1",
                "proj-ops",
                "ops-oncall",
                "Prod Alerts",
                "webhook",
                "https://alerts.example.com/feed",
                "{}",
                "0 */5 * * * *",
                true,
                null,
                null,
                now,
                now);
        signalSourceRepository.create(src);
        assertEquals(1, signalSourceRepository.listEnabled().size());
        assertEquals(1, signalSourceRepository.updatePollState("src-1", now.plusSeconds(30), "etag-99"));
        assertEquals(
                "etag-99",
                signalSourceRepository.findById("src-1").orElseThrow().lastFingerprint());

        // Zero-token deduplication via UNIQUE (source_id, content_hash)
        SignalEventRecord ev1 = new SignalEventRecord(
                "ev-1",
                "src-1",
                "sha256-item-1",
                "CPU spike on node-1",
                "https://alerts.example.com/1",
                "{\"cpu\":98}",
                null,
                "pending",
                "",
                null,
                "ops-oncall",
                null,
                now);
        SignalEventRecord dupEv = new SignalEventRecord(
                "ev-2",
                "src-1",
                "sha256-item-1",
                "CPU spike on node-1 (duplicate)",
                "https://alerts.example.com/1",
                "{\"cpu\":98}",
                null,
                "pending",
                "",
                null,
                "ops-oncall",
                null,
                now.plusSeconds(5));
        assertTrue(signalEventRepository.insertIfAbsent(ev1));
        assertFalse(signalEventRepository.insertIfAbsent(dupEv));
        assertTrue(signalEventRepository.existsBySourceAndHash("src-1", "sha256-item-1"));
        assertEquals(1, signalEventRepository.listBySource("src-1", 20, 0).size());

        assertEquals(
                1,
                signalEventRepository.updateGateResult(
                        "ev-1", 0.92, "trigger", "High production impact", "sess-alert-1", "ops-oncall", now));
        SignalEventRecord scored = signalEventRepository.findById("ev-1").orElseThrow();
        assertEquals(0.92, scored.relevanceScore());
        assertEquals("trigger", scored.gateDecision());

        // Proactive digest
        ProactiveDigestRecord digest = new ProactiveDigestRecord(
                "dig-1",
                "u-1",
                "proj-ops",
                "ops-oncall",
                "ev-1",
                "sess-alert-1",
                "Prod CPU Alert Briefing",
                "## Summary\nCPU reached 98% on node-1.",
                "high",
                "dingtalk",
                "pending",
                null,
                now,
                now);
        digestRepository.create(digest);
        assertEquals(1, digestRepository.listByDeliveryStatus("pending", 10).size());
        assertEquals(1, digestRepository.updateDeliveryStatus("dig-1", "delivered", now.plusSeconds(10)));
        assertEquals(
                "delivered",
                digestRepository.findBySessionId("sess-alert-1").orElseThrow().deliveryStatus());

        // High-risk tool HITL approval requests with CAS decision & expiry
        ToolApprovalRecord pendingApproval = new ToolApprovalRecord(
                "apr-1",
                "sess-alert-1",
                "run-1",
                "ops-oncall",
                "u-1",
                "call-1",
                "shell_exec",
                "{\"cmd\":\"kubectl rollout restart deploy/api\"}",
                "high",
                "pending",
                null,
                "",
                now.plusSeconds(600),
                null,
                now,
                now);
        ToolApprovalRecord expiredApproval = new ToolApprovalRecord(
                "apr-2",
                "sess-alert-1",
                "run-1",
                "ops-oncall",
                "u-1",
                "call-2",
                "shell_exec",
                "{\"cmd\":\"rm -rf /tmp/cache\"}",
                "critical",
                "pending",
                null,
                "",
                now.minusSeconds(10),
                null,
                now.minusSeconds(60),
                now.minusSeconds(60));
        approvalRepository.create(pendingApproval);
        approvalRepository.create(expiredApproval);

        assertEquals(2, approvalRepository.listPendingByUser("u-1").size());
        assertEquals(1, approvalRepository.decide("apr-1", "pending", "approved", "u-1", "LGTM", now.plusSeconds(5)));
        // Duplicate decision must fail CAS
        assertEquals(
                0, approvalRepository.decide("apr-1", "pending", "rejected", "u-1", "Too late", now.plusSeconds(6)));
        assertEquals(
                "approved", approvalRepository.findById("apr-1").orElseThrow().status());

        assertEquals(1, approvalRepository.markExpired(now));
        assertEquals(
                "expired", approvalRepository.findById("apr-2").orElseThrow().status());
    }

    @Test
    void supportsPersonalDwsAndLarkRepositoriesWithFilteringAndCasTransitions() {
        Instant now = Instant.parse("2026-12-13T04:00:00Z");

        JdbcDwsAutoReplySettingsRepository dwsSettingsRepo = new JdbcDwsAutoReplySettingsRepository(jdbcTemplate);
        JdbcDwsAutoReplyLogRepository dwsLogRepo = new JdbcDwsAutoReplyLogRepository(jdbcTemplate);

        DwsAutoReplySettingsRecord dwsSaved = dwsSettingsRepo.save(new DwsAutoReplySettingsRecord(
                "u-1",
                true,
                DwsAutoReplySettingsRecord.MODE_DRAFT,
                DwsAutoReplySettingsRecord.SCOPE_BOTH,
                "general-assistant",
                "简短回复",
                List.of("HR通知"),
                30,
                60,
                0L,
                now,
                now));
        assertEquals(1L, dwsSaved.version());
        assertEquals(1, dwsSettingsRepo.listEnabled().size());

        assertTrue(dwsLogRepo.createIfAbsent(new DwsAutoReplyLogRecord(
                "dwsr-1",
                "u-1",
                "ev-1",
                "direct",
                "cid-1",
                "odid-zhang",
                "张三",
                "下午评审会几点开始？",
                "下午三点在301会议室。",
                DwsAutoReplyLogRecord.STATUS_DRAFT,
                "待确认",
                now,
                now)));
        assertFalse(dwsLogRepo.createIfAbsent(new DwsAutoReplyLogRecord(
                "dwsr-dup",
                "u-1",
                "ev-1",
                "direct",
                "cid-1",
                "odid-zhang",
                "张三",
                "dup",
                "",
                DwsAutoReplyLogRecord.STATUS_DRAFT,
                "",
                now,
                now)));
        assertEquals(1L, dwsLogRepo.countByUserAndStatus("u-1", DwsAutoReplyLogRecord.STATUS_DRAFT));
        assertEquals(
                1, dwsLogRepo.listRecentByUser("u-1", "draft", "odid-zhang", 10).size());
        assertEquals(
                1,
                dwsLogRepo.transition(
                        "dwsr-1",
                        "u-1",
                        DwsAutoReplyLogRecord.STATUS_DRAFT,
                        DwsAutoReplyLogRecord.STATUS_SENT,
                        "已发送回复",
                        "ok",
                        now.plusSeconds(10)));
        assertEquals(0L, dwsLogRepo.countByUserAndStatus("u-1", DwsAutoReplyLogRecord.STATUS_DRAFT));
        assertEquals(1L, dwsLogRepo.countByUserAndStatus("u-1", DwsAutoReplyLogRecord.STATUS_SENT));

        JdbcLarkAutoReplySettingsRepository larkSettingsRepo = new JdbcLarkAutoReplySettingsRepository(jdbcTemplate);
        JdbcLarkAutoReplyLogRepository larkLogRepo = new JdbcLarkAutoReplyLogRepository(jdbcTemplate);

        LarkAutoReplySettingsRecord larkSaved = larkSettingsRepo.save(new LarkAutoReplySettingsRecord(
                "u-1",
                true,
                LarkAutoReplySettingsRecord.MODE_WHITELIST_AUTO,
                "general-assistant",
                "oc_chat_1,oc_chat_2",
                15,
                "oc_chat_1",
                "ou_boss",
                List.of("通知机器人"),
                "工作日回复",
                "-- 飞书助理",
                50,
                30,
                0L,
                now,
                now));
        assertEquals(1L, larkSaved.version());
        assertEquals(1, larkSettingsRepo.listEnabled().size());

        assertTrue(larkLogRepo.createIfAbsent(new LarkAutoReplyLogRecord(
                "lrkr-1",
                "u-1",
                "om_1",
                "oc_chat_1",
                "om_1",
                "ou_li",
                "李四",
                "需求文档发一下",
                "马上发给你。",
                LarkAutoReplyLogRecord.STATUS_DRAFT,
                "待确认",
                now,
                now)));
        assertTrue(larkLogRepo.createIfAbsent(new LarkAutoReplyLogRecord(
                "lrkr-2",
                "u-1",
                "om_2",
                "oc_chat_2",
                "om_2",
                "ou_boss",
                "王总",
                "进度如何",
                "进展顺利。",
                LarkAutoReplyLogRecord.STATUS_SENT,
                "自动回复",
                now.plusSeconds(5),
                now.plusSeconds(5))));

        assertEquals(1L, larkLogRepo.countByUserAndStatus("u-1", LarkAutoReplyLogRecord.STATUS_DRAFT));
        assertEquals(1L, larkLogRepo.countSentSince("u-1", now));
        assertEquals(
                1, larkLogRepo.listRecentByUser("u-1", "draft", "ou_li", 10).size());
        assertEquals(1, larkLogRepo.listRecentByUser("u-1", "sent", "进度", 10).size());
        assertEquals(2, larkLogRepo.listRecentByUser("u-1", 10).size());
        assertEquals(
                1,
                larkLogRepo.transition(
                        "lrkr-1",
                        "u-1",
                        LarkAutoReplyLogRecord.STATUS_DRAFT,
                        LarkAutoReplyLogRecord.STATUS_DISCARDED,
                        null,
                        "已丢弃",
                        now.plusSeconds(20)));
        assertEquals(
                0,
                larkLogRepo.transition(
                        "lrkr-1",
                        "u-1",
                        LarkAutoReplyLogRecord.STATUS_DRAFT,
                        LarkAutoReplyLogRecord.STATUS_SENT,
                        "重复发送",
                        "fail",
                        now.plusSeconds(25)));
    }
}
