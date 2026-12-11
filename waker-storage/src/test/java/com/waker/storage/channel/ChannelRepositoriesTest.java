package com.waker.storage.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.storage.user.JdbcUserRepository;
import com.waker.storage.user.UserRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class ChannelRepositoriesTest {

    private JdbcTemplate jdbcTemplate;
    private JdbcUserRepository userRepository;
    private JdbcChannelThreadBindingRepository jdbcBindingRepo;
    private JdbcChannelConnectionRepository jdbcConnRepo;
    private JdbcChannelConnectCodeRepository jdbcCodeRepo;
    private JdbcChannelRuntimeConfigRepository jdbcConfigRepo;

    @BeforeEach
    void setUp() {
        String dbName = "waker_chan_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbcTemplate = new JdbcTemplate(dataSource);
        userRepository = new JdbcUserRepository(jdbcTemplate);
        jdbcBindingRepo = new JdbcChannelThreadBindingRepository(jdbcTemplate);
        jdbcConnRepo = new JdbcChannelConnectionRepository(jdbcTemplate);
        jdbcCodeRepo = new JdbcChannelConnectCodeRepository(jdbcTemplate);
        jdbcConfigRepo = new JdbcChannelRuntimeConfigRepository(
                jdbcTemplate, ChannelSecretCrypto.withKey("test-channel-encryption-secret-key"));
    }

    @Test
    void jdbcRepositoriesPersistSessionIdEmployeeIdAtomicConnectCodesAndEncryptedConfigs() throws Exception {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        userRepository.create(new UserRecord("u-1", "alice", "alice@local", "h", "admin", true, 1, "{}", now, now));

        // 1. Thread bindings with session_id and employee_id
        ChannelThreadBindingRecord b1 = jdbcBindingRepo.upsert(
                "u-1",
                "dingtalk",
                "chat-grp-1",
                "staff-alice",
                "thread-uuid-1",
                "proactive:proj-1:ev-1",
                "ops-oncall",
                "{\"group_chat\":true}");
        assertEquals("thread-uuid-1", b1.threadId());
        assertEquals("proactive:proj-1:ev-1", b1.sessionId());
        assertEquals("ops-oncall", b1.employeeId());

        ChannelThreadBindingRecord b2 = jdbcBindingRepo.upsert(
                "u-1",
                "dingtalk",
                "chat-grp-1",
                "staff-bob",
                "thread-uuid-2",
                "thread-uuid-2",
                "research-analyst",
                "{}");
        assertEquals(
                2,
                jdbcBindingRepo.listByChannelAndChat("dingtalk", "chat-grp-1").size());
        assertTrue(jdbcBindingRepo.findBySessionId("proactive:proj-1:ev-1").isPresent());
        assertEquals(
                "ops-oncall",
                jdbcBindingRepo
                        .findBySessionId("proactive:proj-1:ev-1")
                        .orElseThrow()
                        .employeeId());
        assertTrue(jdbcBindingRepo
                .findLatestByChannelAndChat("dingtalk", "chat-grp-1")
                .isPresent());
        assertTrue(jdbcBindingRepo.findLatestByUserAndChannel("u-1", "dingtalk").isPresent());
        assertEquals(2, jdbcBindingRepo.listByUser("u-1").size());
        assertEquals("staff-bob", b2.externalUserId());

        // Update existing binding -> switches employee & sessionId cleanly
        ChannelThreadBindingRecord updated = jdbcBindingRepo.upsert(
                "u-1",
                "dingtalk",
                "chat-grp-1",
                "staff-alice",
                "thread-uuid-1",
                "thread-uuid-1",
                "research-analyst",
                "{\"switched\":true}");
        assertEquals(b1.id(), updated.id());
        assertEquals("research-analyst", updated.employeeId());
        assertEquals("thread-uuid-1", updated.sessionId());
        assertEquals(1, jdbcBindingRepo.deleteByChannelAndUser("dingtalk", "staff-bob"));

        // 2. Connections
        ChannelConnectionRecord conn = jdbcConnRepo.upsertConnected(
                "u-1",
                "dingtalk",
                "staff-alice",
                "Alice",
                "corp-1",
                "SRE Group",
                "[\"im:chat\"]",
                "{\"notification_group_name\":\"SRE\"}");
        assertEquals("connected", conn.status());
        assertEquals(
                1,
                jdbcConnRepo.listConnectedByOwnerAndProvider("u-1", "dingtalk").size());
        assertTrue(jdbcConnRepo
                .findConnectedByProviderAndExternalAccount("dingtalk", "staff-alice")
                .isPresent());
        assertEquals(1, jdbcConnRepo.disconnectByIdAndOwner(conn.id(), "u-1"));
        assertTrue(jdbcConnRepo
                .findConnectedByProviderAndExternalAccount("dingtalk", "staff-alice")
                .isEmpty());

        // 3. Connect codes: cap enforcement & concurrent atomic consume
        assertTrue(jdbcCodeRepo.createWithinCap("u-1", "dingtalk", "code-1", now.plusSeconds(300), 2, now, "{}"));
        assertTrue(jdbcCodeRepo.createWithinCap("u-1", "dingtalk", "code-2", now.plusSeconds(300), 2, now, "{}"));
        assertFalse(jdbcCodeRepo.createWithinCap("u-1", "dingtalk", "code-3", now.plusSeconds(300), 2, now, "{}"));

        // Wrong provider or expired code cannot consume
        assertTrue(
                jdbcCodeRepo.consumeCode("wechat", "code-1", now.plusSeconds(5)).isEmpty());
        assertTrue(jdbcCodeRepo
                .consumeCode("dingtalk", "code-1", now.plusSeconds(301))
                .isEmpty());

        // Race 16 virtual threads to consume code-2 -> exactly 1 wins
        AtomicInteger wins = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                tasks.add(() -> {
                    boolean won = jdbcCodeRepo
                            .consumeCode("dingtalk", "code-2", now.plusSeconds(10))
                            .isPresent();
                    if (won) {
                        wins.incrementAndGet();
                    }
                    return won;
                });
            }
            for (Future<Boolean> f : executor.invokeAll(tasks)) {
                f.get();
            }
        }
        assertEquals(1, wins.get());

        // 4. Runtime config: AES-GCM encryption at rest, transparent decryption on read, optimistic locking
        ChannelRuntimeConfigRecord saved = jdbcConfigRepo.save(
                "dingtalk", true, "{\"client_id\":\"cid-1\",\"client_secret\":\"super-secret-value\"}");
        assertEquals(1L, saved.version());
        assertTrue(saved.configJson().contains("super-secret-value"));

        String rawDbJson = jdbcTemplate.queryForObject(
                "SELECT config_json FROM channel_runtime_configs WHERE provider = 'dingtalk'", String.class);
        assertFalse(rawDbJson.contains("super-secret-value"));
        assertTrue(rawDbJson.contains(ChannelSecretCrypto.ENCRYPTED_PREFIX));

        // Optimistic version update
        assertTrue(jdbcConfigRepo
                .saveIfVersion("dingtalk", true, "{\"client_id\":\"cid-2\",\"client_secret\":\"s2\"}", 99L)
                .isEmpty());
        ChannelRuntimeConfigRecord v2 = jdbcConfigRepo
                .saveIfVersion("dingtalk", true, "{\"client_id\":\"cid-2\",\"client_secret\":\"s2\"}", 1L)
                .orElseThrow();
        assertEquals(2L, v2.version());
        assertTrue(v2.configJson().contains("s2"));
        assertEquals(1, jdbcConfigRepo.listAll().size());
        assertEquals(1, jdbcConfigRepo.deleteByProvider("dingtalk"));
    }

    @Test
    void inMemoryRepositoriesSupportThreadSafeCrudOptimisticVersionsAndCryptoMasking() throws Exception {
        ChannelSecretCrypto crypto = ChannelSecretCrypto.withKey("in-memory-secret-key");
        InMemoryChannelThreadBindingRepository bindingRepo = new InMemoryChannelThreadBindingRepository();
        InMemoryChannelConnectionRepository connRepo = new InMemoryChannelConnectionRepository();
        InMemoryChannelConnectCodeRepository codeRepo = new InMemoryChannelConnectCodeRepository();
        InMemoryChannelRuntimeConfigRepository configRepo = new InMemoryChannelRuntimeConfigRepository(crypto);

        Instant now = Instant.parse("2026-12-11T10:00:00Z");

        // Bindings
        bindingRepo.upsert("u1", "wechat", "wx-chat-1", "wx-u1", "th-1", "proactive:p1:e1", "ops-oncall", "{}");
        assertEquals(
                "ops-oncall",
                bindingRepo.findBySessionId("proactive:p1:e1").orElseThrow().employeeId());
        assertEquals(
                "th-1",
                bindingRepo
                        .findLatestByChannelAndChat("wechat", "wx-chat-1")
                        .orElseThrow()
                        .threadId());
        assertEquals(
                "wx-chat-1",
                bindingRepo
                        .findLatestByUserAndChannel("u1", "wechat")
                        .orElseThrow()
                        .externalChatId());

        // Connections
        ChannelConnectionRecord c1 = connRepo.upsertConnected("u1", "wechat", "wx-u1", "Alice", null, null, null, null);
        assertEquals(1, connRepo.listConnectedByOwnerAndProvider("u1", "wechat").size());
        assertEquals(1, connRepo.disconnectAllByProvider("wechat"));
        assertTrue(connRepo.findConnectedByProviderAndExternalAccount("wechat", "wx-u1")
                .isEmpty());
        assertEquals(
                "revoked",
                connRepo.findByProviderAndExternalAccount("wechat", "wx-u1")
                        .orElseThrow()
                        .status());
        assertNotEquals(null, c1.id());

        // Concurrent atomic code consumption
        assertTrue(codeRepo.createWithinCap("u1", "wechat", "wx-code", now.plusSeconds(120), 2, now, "{}"));
        AtomicInteger codeWins = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                tasks.add(() -> {
                    boolean ok = codeRepo.consumeCode("wechat", "wx-code", now.plusSeconds(1))
                            .isPresent();
                    if (ok) {
                        codeWins.incrementAndGet();
                    }
                    return ok;
                });
            }
            for (Future<Boolean> f : executor.invokeAll(tasks)) {
                f.get();
            }
        }
        assertEquals(1, codeWins.get());

        // Runtime config crypto & masking
        ChannelRuntimeConfigRecord cfg1 = configRepo
                .saveIfVersion(
                        "wechat",
                        true,
                        "{\"bot_token\":\"tok-plain-123\",\"base_url\":\"https://ilinkai.weixin.qq.com\"}",
                        0)
                .orElseThrow();
        assertEquals(1L, cfg1.version());
        assertTrue(cfg1.configJson().contains("tok-plain-123"));
        String storedRaw = configRepo.findRawStoredConfigJson("wechat").orElseThrow();
        assertFalse(storedRaw.contains("tok-plain-123"));
        assertTrue(storedRaw.contains(ChannelSecretCrypto.ENCRYPTED_PREFIX));

        String masked = ChannelSecretCrypto.maskSensitiveJson(cfg1.configJson());
        assertFalse(masked.contains("tok-plain-123"));
        assertTrue(masked.contains(ChannelSecretCrypto.MASKED_VALUE));
        assertTrue(configRepo.saveIfVersion("wechat", true, "{}", 99L).isEmpty());
    }
}
