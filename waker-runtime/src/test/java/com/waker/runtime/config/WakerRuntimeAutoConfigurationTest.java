package com.waker.runtime.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.employee.PersistentDigitalEmployeeRegistry;
import com.waker.runtime.mcp.McpClientManager;
import com.waker.runtime.mcp.McpOAuthTokenStore;
import com.waker.runtime.mcp.McpServerConfig;
import com.waker.runtime.mcp.McpTaskLeaseManager;
import com.waker.runtime.skills.SkillCatalog;
import com.waker.runtime.skills.SkillInstaller;
import com.waker.runtime.skills.SkillMutationService;
import com.waker.runtime.state.RedisAgentStateStore;
import com.waker.storage.employee.DigitalEmployeeRepository;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
                    assertNotNull(ctx.getBean(McpOAuthTokenStore.class));
                    assertNotNull(ctx.getBean(McpTaskLeaseManager.class));
                    assertNotNull(ctx.getBean(McpClientManager.class));
                    assertNotNull(ctx.getBean(SkillCatalog.class));
                    assertNotNull(ctx.getBean(SkillInstaller.class));
                    assertNotNull(ctx.getBean(SkillMutationService.class));
                    assertNotNull(ctx.getBean(DigitalEmployeeAgentFactory.class));
                    assertTrue(ctx.getBean(McpClientManager.class).listServers().isEmpty());
                    assertTrue(ctx.getBean(SkillCatalog.class).listAll().isEmpty());
                });
    }

    @Test
    void bindsMcpAndSkillsPropertiesAndRespectsCustomBeanOverrides() throws IOException {
        Path sharedSkills = tempDir.resolve("shared-skills");
        Path skillDir = sharedSkills.resolve("sample-skill");
        Files.createDirectories(skillDir);
        Files.writeString(
                skillDir.resolve("SKILL.md"),
                """
                        ---
                        name: sample-skill
                        description: Sample skill discovered from configured root
                        tags: [demo]
                        ---
                        Full body instructions.
                        """,
                StandardCharsets.UTF_8);

        contextRunner
                .withPropertyValues(
                        "waker.runtime.workspace-root=" + tempDir.resolve("ws"),
                        "waker.runtime.skills.shared-root=" + sharedSkills,
                        "waker.runtime.skills.max-archive-entries=250",
                        "waker.runtime.mcp.lease-ttl-seconds=120",
                        "waker.runtime.mcp.servers.github.transport=streamable-http",
                        "waker.runtime.mcp.servers.github.url=https://mcp.example.com/github",
                        "waker.runtime.mcp.servers.github.allow-tools[0]=search_code",
                        "waker.runtime.mcp.servers.github.deny-tools[0]=delete_repo")
                .run(ctx -> {
                    McpClientManager mcpManager = ctx.getBean(McpClientManager.class);
                    McpServerConfig github = mcpManager.getServer("github").orElseThrow();
                    assertEquals(McpServerConfig.Transport.STREAMABLE_HTTP, github.transport());
                    assertEquals(List.of("search_code"), github.allowTools());
                    assertEquals(List.of("delete_repo"), github.denyTools());

                    SkillCatalog catalog = ctx.getBean(SkillCatalog.class);
                    assertEquals(1, catalog.listEnabled().size());
                    assertEquals("sample-skill", catalog.listEnabled().get(0).name());

                    SkillInstaller installer = ctx.getBean(SkillInstaller.class);
                    assertEquals(250, installer.limits().maxEntries());
                });

        SkillCatalog customCatalog = SkillCatalog.empty();
        contextRunner
                .withBean(SkillCatalog.class, () -> customCatalog)
                .withPropertyValues(
                        "waker.runtime.workspace-root=" + tempDir.resolve("ws2"),
                        "waker.runtime.skills.shared-root=" + sharedSkills)
                .run(ctx -> assertSame(customCatalog, ctx.getBean(SkillCatalog.class)));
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
