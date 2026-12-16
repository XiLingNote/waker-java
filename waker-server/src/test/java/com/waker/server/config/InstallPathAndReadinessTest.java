package com.waker.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.DefaultWakerLlmModelFactory;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.server.api.HealthController;
import com.waker.server.auth.AuthProperties;
import io.agentscope.core.model.transport.HttpTransport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

class InstallPathAndReadinessTest {

    @TempDir
    Path tempDir;

    @Test
    void dotenvParserHandlesBomExportQuotesEscapesAndInlineComments() throws IOException {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(
                envFile,
                "\uFEFF# Comment line\n"
                        + "SERVER_PORT=9010 # custom port\n"
                        + "export LLM_DEFAULT_MODEL=\"gpt-4o-mini\"\n"
                        + "DB_PASSWORD='raw#password#with#hashes'\n"
                        + "GREETING=\"line1\\nline2\\\"quoted\\\"\"\n",
                StandardCharsets.UTF_8);

        MockEnvironment env = new MockEnvironment();
        env.setProperty("waker.dotenv.path", envFile.toString());
        // Simulate higher-priority explicit property overriding .env
        env.setProperty("SERVER_PORT", "9020");

        DotenvEnvironmentPostProcessor processor = new DotenvEnvironmentPostProcessor();
        processor.postProcessEnvironment(env, new SpringApplication());

        // Explicit environment property wins over .env
        assertEquals("9020", env.getProperty("SERVER_PORT"));
        // Values absent from OS/CLI environment come from .env
        assertEquals("gpt-4o-mini", env.getProperty("LLM_DEFAULT_MODEL"));
        assertEquals("raw#password#with#hashes", env.getProperty("DB_PASSWORD"));
        assertEquals("line1\nline2\"quoted\"", env.getProperty("GREETING"));
        // Without explicit DB_URL, auto storage mode defaults cleanly to zero-container memory mode
        assertEquals("memory", env.getProperty("waker.storage.effective-mode"));
        assertTrue(env.getProperty("spring.autoconfigure.exclude", "").contains("DataSourceAutoConfiguration"));
    }

    @Test
    void storageModeSwitchesToJdbcWhenExplicitDbUrlIsProvided() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("waker.dotenv.enabled", "false");
        env.setProperty("DB_URL", "jdbc:postgresql://127.0.0.1:5432/waker_java");

        DotenvEnvironmentPostProcessor processor = new DotenvEnvironmentPostProcessor();
        processor.postProcessEnvironment(env, new SpringApplication());

        assertEquals("jdbc", env.getProperty("waker.storage.effective-mode"));
        assertFalse(env.getProperty("spring.autoconfigure.exclude", "").contains("DataSourceAutoConfiguration"));
    }

    @Test
    void startupValidatorRejectsUneditedPlaceholdersAndMissingRequiredLlmKey() {
        MockEnvironment env = new MockEnvironment();
        AuthProperties placeholderAuth = new AuthProperties(
                true, "replace-with-at-least-32-bytes-random-jwt-secret", 3600, 5, 300, false, "wkp_");
        WakerRuntimeProperties.LlmProperties placeholderLlm = new WakerRuntimeProperties.LlmProperties(
                "https://api.openai.com/v1",
                "replace-with-llm-gateway-key",
                null,
                true,
                5000L,
                true,
                8,
                2,
                100L,
                500L,
                List.of(),
                false,
                true);
        WakerRuntimeProperties runtimeProps = new WakerRuntimeProperties(
                tempDir.toString(),
                "gpt-4o-mini",
                2,
                placeholderLlm,
                WakerRuntimeProperties.StudioProperties.defaults());

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        WakerLlmModelFactory defaultFactory = new DefaultWakerLlmModelFactory(
                runtimeProps, limiter, mock(HttpTransport.class), LlmMetricsRecorder.noop(limiter));

        WakerStartupConfigValidator failingValidator = new WakerStartupConfigValidator(
                env, placeholderAuth, runtimeProps, providerOf(null), providerOf(defaultFactory));

        IllegalStateException ex =
                assertThrows(IllegalStateException.class, failingValidator::afterSingletonsInstantiated);
        assertTrue(ex.getMessage().contains("AUTH_JWT_SECRET"));
        assertTrue(ex.getMessage().contains("LLM_API_KEY"));

        // Enabling mock mode allows starting without LLM_API_KEY when AUTH_JWT_SECRET is valid
        AuthProperties validAuth = new AuthProperties(
                true, "valid-production-jwt-secret-with-at-least-32-bytes!", 3600, 5, 300, false, "wkp_");
        WakerRuntimeProperties mockRuntimeProps = new WakerRuntimeProperties(
                tempDir.toString(),
                "gpt-4o-mini",
                2,
                new WakerRuntimeProperties.LlmProperties(
                        "https://api.openai.com/v1",
                        "",
                        null,
                        true,
                        5000L,
                        true,
                        8,
                        2,
                        100L,
                        500L,
                        List.of(),
                        true,
                        true),
                WakerRuntimeProperties.StudioProperties.defaults());
        WakerStartupConfigValidator mockValidator = new WakerStartupConfigValidator(
                env, validAuth, mockRuntimeProps, providerOf(null), providerOf(defaultFactory));
        mockValidator.afterSingletonsInstantiated();
    }

    @Test
    void readinessProbeChecksDatabaseRedisAndLlmAndReturns503OnFailure() {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        LlmMetricsRecorder metrics = LlmMetricsRecorder.noop(limiter);

        // 1. Failing JDBC probe -> 503 DOWN
        JdbcTemplate brokenJdbc = mock(JdbcTemplate.class);
        when(brokenJdbc.queryForObject("SELECT 1", Integer.class))
                .thenThrow(new CannotGetJdbcConnectionException("db unreachable"));
        WakerRuntimeProperties validProps = new WakerRuntimeProperties(
                tempDir.toString(),
                "gpt-4o-mini",
                2,
                new WakerRuntimeProperties.LlmProperties(
                        "https://api.openai.com/v1", "real-key-for-test", null, true, 5000L, true, 8),
                WakerRuntimeProperties.StudioProperties.defaults());

        HealthController dbDownController = new HealthController(
                limiter, validProps, metrics, providerOf(brokenJdbc), providerOf(null), providerOf(null));
        ResponseEntity<Map<String, Object>> dbDownResp = dbDownController.ready();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, dbDownResp.getStatusCode());
        assertNotNull(dbDownResp.getBody());
        assertEquals("DOWN", dbDownResp.getBody().get("status"));
        assertEquals(false, dbDownResp.getBody().get("ready"));

        // 2. Failing Redis probe when state-store.type=redis -> 503 DOWN
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        RedisConnectionFactory brokenRedisFactory = mock(RedisConnectionFactory.class);
        when(brokenRedis.getConnectionFactory()).thenReturn(brokenRedisFactory);
        when(brokenRedisFactory.getConnection()).thenThrow(new RedisConnectionFailureException("redis unreachable"));

        WakerRuntimeProperties redisStateProps = new WakerRuntimeProperties(
                tempDir.toString(),
                "gpt-4o-mini",
                2,
                new WakerRuntimeProperties.LlmProperties(
                        "https://api.openai.com/v1", "real-key-for-test", null, true, 5000L, true, 8),
                WakerRuntimeProperties.StudioProperties.defaults(),
                new WakerRuntimeProperties.StateStoreProperties("redis", "waker:test", 600L, tempDir.toString()));

        HealthController redisDownController = new HealthController(
                limiter, redisStateProps, metrics, providerOf(null), providerOf(brokenRedis), providerOf(null));
        ResponseEntity<Map<String, Object>> redisDownResp = redisDownController.ready();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, redisDownResp.getStatusCode());
        assertEquals(false, redisDownResp.getBody().get("ready"));

        // 3. Healthy memory + mock LLM mode -> 200 UP
        WakerRuntimeProperties healthyMockProps = new WakerRuntimeProperties(
                tempDir.toString(),
                "gpt-4o-mini",
                2,
                new WakerRuntimeProperties.LlmProperties(
                        "https://api.openai.com/v1",
                        "",
                        null,
                        true,
                        5000L,
                        true,
                        8,
                        2,
                        100L,
                        500L,
                        List.of(),
                        true,
                        true),
                WakerRuntimeProperties.StudioProperties.defaults());
        HealthController healthyController = new HealthController(
                limiter, healthyMockProps, metrics, providerOf(null), providerOf(null), providerOf(null));
        ResponseEntity<Map<String, Object>> okResp = healthyController.ready();
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        assertEquals("UP", okResp.getBody().get("status"));
        assertEquals(true, okResp.getBody().get("ready"));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T instance) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(instance);
        return provider;
    }
}
