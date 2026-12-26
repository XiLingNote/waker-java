package com.waker.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class FlywaySchemaMigrationTest {

    private static final Set<String> EXPECTED_TABLES = Set.of(
            "users",
            "pats",
            "projects",
            "project_documents",
            "threads_meta",
            "runs",
            "checkpoints",
            "run_events",
            "memories",
            "scheduled_tasks",
            "scheduled_task_runs",
            "notification_outbox",
            "subagent_batches",
            "subagent_batch_items",
            "thread_shares",
            "run_feedback",
            "channel_thread_bindings",
            "channel_connections",
            "channel_connect_codes",
            "channel_runtime_configs",
            "digital_employees",
            "signal_sources",
            "signal_events",
            "proactive_digests",
            "tool_approval_requests",
            "dws_auto_reply_settings",
            "dws_auto_reply_logs",
            "lark_auto_reply_settings",
            "lark_auto_reply_logs");

    @Test
    void migratesAllCoreAndWakerProactiveTablesAndEnforcesConstraints() {
        String dbName = "waker_flyway_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");

        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load();
        MigrateResult result = flyway.migrate();

        assertEquals(11, result.migrationsExecuted);
        assertEquals("011", result.targetSchemaVersion);

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        List<String> actualTables = jdbc.queryForList(
                "SELECT LOWER(table_name) FROM information_schema.tables WHERE table_schema = 'public'", String.class);
        Set<String> actualSet = actualTables.stream().collect(Collectors.toSet());

        for (String expected : EXPECTED_TABLES) {
            assertTrue(actualSet.contains(expected), "Missing expected table after Flyway migration: " + expected);
        }

        // Verify V011 receipt and dead-letter columns on notification_outbox
        Set<String> outboxColumns = jdbc
                .queryForList(
                        "SELECT LOWER(column_name) FROM information_schema.columns "
                                + "WHERE table_schema = 'public' AND LOWER(table_name) = 'notification_outbox'",
                        String.class)
                .stream()
                .collect(Collectors.toSet());
        assertTrue(outboxColumns.contains("max_retries"), "Missing max_retries column on notification_outbox");
        assertTrue(
                outboxColumns.contains("delivery_receipt"), "Missing delivery_receipt column on notification_outbox");
        assertTrue(outboxColumns.contains("delivered_at"), "Missing delivered_at column on notification_outbox");

        // Verify foreign key cascade & unique constraints
        jdbc.update(
                "INSERT INTO users (id, username, email, password_hash, role) VALUES ('u1', 'alice', 'a@local', 'h', 'admin')");
        jdbc.update("INSERT INTO projects (id, user_id, name) VALUES ('p1', 'u1', 'Ops')");
        jdbc.update("INSERT INTO signal_sources (id, user_id, project_id, name, source_type, endpoint_url) "
                + "VALUES ('s1', 'u1', 'p1', 'RSS', 'rss', 'https://example.com/feed')");
        jdbc.update("INSERT INTO signal_events (id, source_id, content_hash, title, payload_json) "
                + "VALUES ('e1', 's1', 'hash-1', 'Alert', '{}')");

        // Duplicate (source_id, content_hash) must violate unique constraint
        assertThrows(
                DataIntegrityViolationException.class,
                () -> jdbc.update("INSERT INTO signal_events (id, source_id, content_hash, title, payload_json) "
                        + "VALUES ('e2', 's1', 'hash-1', 'Dup Alert', '{}')"));

        // Foreign key violation for non-existent project_id
        assertThrows(
                DataIntegrityViolationException.class,
                () -> jdbc.update(
                        "INSERT INTO signal_sources (id, user_id, project_id, name, source_type, endpoint_url) "
                                + "VALUES ('s-bad', 'u1', 'missing-project', 'Bad', 'rss', 'https://example.com')"));

        // Verify widened VARCHAR(128) thread_id supports proactive:{uuid}:{uuid} session IDs (> 64 chars)
        String longProactiveThreadId = "proactive:" + UUID.randomUUID() + ":" + UUID.randomUUID();
        assertTrue(longProactiveThreadId.length() > 64);
        jdbc.update(
                "INSERT INTO threads_meta (thread_id, user_id, title, agent_name) VALUES (?, 'u1', 'Briefing', 'ops-oncall')",
                longProactiveThreadId);
        assertEquals(
                1,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM threads_meta WHERE thread_id = ?", Integer.class, longProactiveThreadId));

        // Deleting project cascades to signal_sources and signal_events
        jdbc.update("DELETE FROM projects WHERE id = 'p1'");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM signal_sources", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM signal_events", Integer.class));
    }

    @Test
    void v006SeedsDefaultEmployeeCapabilitiesWithoutOverwritingCustomizations() {
        String dbName = "waker_flyway_v006_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");

        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .target("005")
                .load()
                .migrate();

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO digital_employees (employee_id, employee_no, name, allowed_tools_json, skills_json) "
                + "VALUES ('general-assistant', 'EMP-001', '通用助手', '[]', '')");
        jdbc.update("INSERT INTO digital_employees (employee_id, employee_no, name, allowed_tools_json, skills_json) "
                + "VALUES ('research-analyst', 'EMP-002', '研究分析师', '[\"web\"]', '[]')");
        jdbc.update("INSERT INTO digital_employees (employee_id, employee_no, name, allowed_tools_json, skills_json) "
                + "VALUES ('ops-oncall', 'EMP-003', '运维值守专员', '[\"bash\"]', '[\"custom-ops\"]')");

        MigrateResult upgrade = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .target("006")
                .load()
                .migrate();
        assertEquals(1, upgrade.migrationsExecuted);
        assertEquals("006", upgrade.targetSchemaVersion);

        assertEquals(
                "[\"filesystem\",\"bash\",\"web\",\"knowledge\",\"memory\",\"media\",\"parallel-search\"]",
                jdbc.queryForObject(
                        "SELECT allowed_tools_json FROM digital_employees WHERE employee_id = 'general-assistant'",
                        String.class));
        assertEquals(
                "[\"deep-research\",\"data-analysis\",\"chart-visualization\",\"ppt-generation\",\"image-generation\",\"newsletter-generation\",\"dingtalk-cli\"]",
                jdbc.queryForObject(
                        "SELECT skills_json FROM digital_employees WHERE employee_id = 'general-assistant'",
                        String.class));

        // Admin-customized allowed_tools_json is preserved while empty skills_json is populated
        assertEquals(
                "[\"web\"]",
                jdbc.queryForObject(
                        "SELECT allowed_tools_json FROM digital_employees WHERE employee_id = 'research-analyst'",
                        String.class));
        assertEquals(
                "[\"deep-research\",\"systematic-literature-review\",\"github-deep-research\",\"consulting-analysis\",\"data-analysis\",\"chart-visualization\",\"image-generation\"]",
                jdbc.queryForObject(
                        "SELECT skills_json FROM digital_employees WHERE employee_id = 'research-analyst'",
                        String.class));

        // Fully admin-customized row is left untouched
        assertEquals(
                "[\"bash\"]",
                jdbc.queryForObject(
                        "SELECT allowed_tools_json FROM digital_employees WHERE employee_id = 'ops-oncall'",
                        String.class));
        assertEquals(
                "[\"custom-ops\"]",
                jdbc.queryForObject(
                        "SELECT skills_json FROM digital_employees WHERE employee_id = 'ops-oncall'", String.class));

        // Upgrading to V007 appends frontend-design for general-assistant & research-analyst while keeping ops-oncall
        // untouched
        MigrateResult upgradeV7 = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .target("7")
                .load()
                .migrate();
        assertEquals(1, upgradeV7.migrationsExecuted);
        assertEquals("007", upgradeV7.targetSchemaVersion);
        assertEquals(
                "[\"deep-research\",\"data-analysis\",\"chart-visualization\",\"ppt-generation\",\"image-generation\",\"newsletter-generation\",\"dingtalk-cli\",\"frontend-design\"]",
                jdbc.queryForObject(
                        "SELECT skills_json FROM digital_employees WHERE employee_id = 'general-assistant'",
                        String.class));
        assertEquals(
                "[\"deep-research\",\"systematic-literature-review\",\"github-deep-research\",\"consulting-analysis\",\"data-analysis\",\"chart-visualization\",\"image-generation\",\"frontend-design\"]",
                jdbc.queryForObject(
                        "SELECT skills_json FROM digital_employees WHERE employee_id = 'research-analyst'",
                        String.class));
        assertEquals(
                "[\"custom-ops\"]",
                jdbc.queryForObject(
                        "SELECT skills_json FROM digital_employees WHERE employee_id = 'ops-oncall'", String.class));
    }
}
