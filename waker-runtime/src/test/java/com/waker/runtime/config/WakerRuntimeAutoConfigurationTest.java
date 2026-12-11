package com.waker.runtime.config;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.employee.PersistentDigitalEmployeeRegistry;
import com.waker.runtime.state.RedisAgentStateStore;
import com.waker.storage.employee.DigitalEmployeeRepository;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

class WakerRuntimeAutoConfigurationTest {

    @TempDir
    Path tempDir;

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WakerRuntimeAutoConfiguration.class));

    @Test
    void wiresMemoryStateStoreAndInMemoryRegistryByDefault() {
        contextRunner
                .withPropertyValues("waker.runtime.workspace-root=" + tempDir.resolve("ws"))
                .run(ctx -> {
                    assertNotNull(ctx.getBean(AgentStateStore.class));
                    assertInstanceOf(InMemoryAgentStateStore.class, ctx.getBean(AgentStateStore.class));
                    assertInstanceOf(InMemoryDigitalEmployeeRegistry.class, ctx.getBean(DigitalEmployeeRegistry.class));
                });
    }

    @Test
    void wiresFileStateStoreWhenConfigured() {
        contextRunner
                .withPropertyValues(
                        "waker.runtime.workspace-root=" + tempDir.resolve("ws"),
                        "waker.runtime.state-store.type=file",
                        "waker.runtime.state-store.file-root=" + tempDir.resolve("state"))
                .run(ctx -> assertInstanceOf(JsonFileAgentStateStore.class, ctx.getBean(AgentStateStore.class)));
    }

    @Test
    void wiresRedisStateStoreAndPersistentEmployeeRegistryWhenBackingBeansPresent() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        DigitalEmployeeRepository employeeRepo = mock(DigitalEmployeeRepository.class);
        when(employeeRepo.countAll()).thenReturn(3L);

        contextRunner
                .withBean(StringRedisTemplate.class, () -> redisTemplate)
                .withBean(DigitalEmployeeRepository.class, () -> employeeRepo)
                .withPropertyValues(
                        "waker.runtime.workspace-root=" + tempDir.resolve("ws"),
                        "waker.runtime.state-store.type=redis",
                        "waker.runtime.state-store.key-prefix=waker:custom:state",
                        "waker.runtime.state-store.ttl-seconds=900")
                .run(ctx -> {
                    AgentStateStore store = ctx.getBean(AgentStateStore.class);
                    assertInstanceOf(RedisAgentStateStore.class, store);
                    assertTrue(((RedisAgentStateStore) store).ttlSeconds() == 900L);
                    assertInstanceOf(
                            PersistentDigitalEmployeeRegistry.class, ctx.getBean(DigitalEmployeeRegistry.class));
                });
    }

    @Test
    void failsClearlyWhenRedisTypeSelectedWithoutRedisTemplate() {
        contextRunner
                .withPropertyValues(
                        "waker.runtime.workspace-root=" + tempDir.resolve("ws"), "waker.runtime.state-store.type=redis")
                .run(ctx -> {
                    assertNotNull(ctx.getStartupFailure());
                    assertTrue(ctx.getStartupFailure().toString().contains("StringRedisTemplate"));
                });
    }
}
