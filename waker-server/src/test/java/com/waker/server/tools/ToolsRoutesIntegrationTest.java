package com.waker.server.tools;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.runtime.mcp.McpClientManager;
import com.waker.runtime.mcp.McpOAuthTokenStore;
import com.waker.runtime.mcp.McpServerConfig;
import com.waker.runtime.mcp.McpTaskLeaseManager;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Mono;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "waker.workspace.data-dir=${java.io.tmpdir}/waker-tools-ws-${random.uuid}",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-tools-rt-${random.uuid}",
            "waker.runtime.skills.shared-root=${java.io.tmpdir}/waker-tools-skills-${random.uuid}"
        })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ToolsRoutesIntegrationTest {

    @TestConfiguration
    static class StubMcpConfig {

        @Bean(destroyMethod = "close")
        @Primary
        McpClientManager testMcpClientManager(McpOAuthTokenStore tokenStore, McpTaskLeaseManager leaseManager) {
            McpClientManager.McpClientFactory mockFactory = (cfg, headers, env) -> new McpClientWrapper(cfg.name()) {
                @Override
                public Mono<Void> initialize() {
                    return Mono.fromRunnable(() -> this.initialized = true);
                }

                @Override
                public Mono<List<McpSchema.Tool>> listTools() {
                    return Mono.just(List.of(McpSchema.Tool.builder()
                            .name("ping")
                            .description("Health ping")
                            .inputSchema(new McpSchema.JsonSchema("object", Map.of(), List.of(), true, null, null))
                            .build()));
                }

                @Override
                public Mono<McpSchema.CallToolResult> callTool(String name, Map<String, Object> arguments) {
                    return Mono.just(new McpSchema.CallToolResult("pong", false));
                }

                @Override
                public Mono<McpSchema.CallToolResult> callTool(
                        String name, Map<String, Object> arguments, Map<String, Object> meta) {
                    return callTool(name, arguments);
                }

                @Override
                public void close() {
                    this.initialized = false;
                }
            };
            McpClientManager manager = new McpClientManager(
                    tokenStore,
                    leaseManager,
                    mockFactory,
                    null,
                    key -> null,
                    Clock.systemUTC(),
                    Duration.ofMinutes(5),
                    Duration.ofMinutes(10));
            manager.registerServer(McpServerConfig.builder()
                    .name("docs-mcp")
                    .scope(McpServerConfig.Scope.GLOBAL)
                    .transport(McpServerConfig.Transport.STREAMABLE_HTTP)
                    .url("https://mcp.example.com/docs")
                    .build());
            return manager;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private McpClientManager mcpClientManager;

    @Test
    void supportsMcpRoutesAndSkillsInstallEnableDisableSearchReloadAndUninstall() throws Exception {
        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"email\":\"admin@local\",\"password\":\"AdminPass1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode adminJson = objectMapper.readTree(initRes.getResponse().getContentAsString());
        String adminAuth = "Bearer " + adminJson.get("access_token").asText();

        MvcResult regRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"user2\",\"email\":\"user2@local\",\"password\":\"User2Pass1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode user2Json = objectMapper.readTree(regRes.getResponse().getContentAsString());
        String user2Id = user2Json.get("user").get("id").asText();
        String user2Auth = "Bearer " + user2Json.get("access_token").asText();

        // Register a personal MCP server owned by user2
        mcpClientManager.registerServer(McpServerConfig.builder()
                .name("user2-private-mcp")
                .scope(McpServerConfig.Scope.PERSONAL)
                .ownerUserId(user2Id)
                .transport(McpServerConfig.Transport.STREAMABLE_HTTP)
                .url("https://mcp.example.com/private")
                .build());

        // 1. MCP Routes
        mockMvc.perform(get("/api/mcp/servers").header(HttpHeaders.AUTHORIZATION, user2Auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2));

        mockMvc.perform(get("/api/mcp/config").header(HttpHeaders.AUTHORIZATION, user2Auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mcp_servers.docs-mcp.enabled").value(true));

        mockMvc.perform(get("/api/mcp/personal/config").header(HttpHeaders.AUTHORIZATION, user2Auth))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.mcp_servers['user2-private-mcp'].enabled").value(true));

        mockMvc.perform(post("/api/mcp/servers/docs-mcp/health").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HEALTHY"))
                .andExpect(jsonPath("$.healthy").value(true))
                .andExpect(jsonPath("$.server_name").value("docs-mcp"))
                .andExpect(jsonPath("$.tool_count").value(1))
                .andExpect(jsonPath("$.toolCount").value(1));

        // 2. Skills initial state + diagnostics
        mockMvc.perform(get("/api/skills/diagnostics/custom").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagnostics", hasSize(0)));

        // 3. Reject ZipSlip skill archive with 400 PATH_TRAVERSAL_DENIED
        byte[] zipSlipBytes = buildZip(Map.of(
                "../escape.txt", "evil",
                "SKILL.md", "---\nname: bad-skill\ndescription: bad\n---\nbody\n"));
        MockMultipartFile zipSlipFile = new MockMultipartFile("file", "bad-skill.zip", "application/zip", zipSlipBytes);
        mockMvc.perform(multipart("/api/skills/install").file(zipSlipFile).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("PATH_TRAVERSAL_DENIED"));

        // 4. Reject archive missing SKILL.md with 400 INVALID_ARGUMENT
        byte[] missingMdBytes = buildZip(Map.of("README.md", "hello"));
        MockMultipartFile missingMdFile =
                new MockMultipartFile("file", "missing.zip", "application/zip", missingMdBytes);
        mockMvc.perform(multipart("/api/skills/install")
                        .file(missingMdFile)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_ARGUMENT"));

        // 5. Install valid skill archive -> 201 Created
        byte[] validSkillZip = buildZip(Map.of(
                "sql-review/SKILL.md",
                        """
                        ---
                        name: sql-review
                        description: Review PostgreSQL DDL and index safety
                        category: database
                        version: 1.2.0
                        tags: [sql, postgres]
                        ---
                        # SQL Review Guide
                        Always check lock contention before altering tables.
                        """,
                "sql-review/references/checklist.md", "- Check concurrent index creation\n"));
        MockMultipartFile validFile = new MockMultipartFile("file", "sql-review.zip", "application/zip", validSkillZip);

        mockMvc.perform(multipart("/api/skills/install").file(validFile).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("installed"))
                .andExpect(jsonPath("$.name").value("sql-review"));

        // Re-install without overwrite=true returns 409 Conflict
        mockMvc.perform(multipart("/api/skills/install").file(validFile).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isConflict());

        // Re-install with overwrite=true succeeds
        mockMvc.perform(multipart("/api/skills/install")
                        .file(validFile)
                        .param("overwrite", "true")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isCreated());

        // 6. List, search, describe, reload
        mockMvc.perform(get("/api/skills").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.skills[0].name").value("sql-review"));

        mockMvc.perform(get("/api/skills/search")
                        .param("q", "postgres index")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results", hasSize(1)))
                .andExpect(jsonPath("$.results[0].metadata.name").value("sql-review"));

        mockMvc.perform(get("/api/skills/sql-review").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body_markdown", containsString("Always check lock contention")))
                .andExpect(jsonPath("$.auxiliary_files[0]").value("references/checklist.md"));

        mockMvc.perform(post("/api/skills/reload").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"))
                .andExpect(jsonPath("$.total").value(1));

        // 7. Disable -> 403 on default describe, accessible with include_disabled=true -> Enable
        mockMvc.perform(post("/api/skills/sql-review/disable").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));

        mockMvc.perform(get("/api/skills/sql-review").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/skills/sql-review")
                        .param("include_disabled", "true")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metadata.enabled").value(false));

        mockMvc.perform(post("/api/skills/sql-review/enable").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));

        // 8. Uninstall skill -> list empty -> second delete returns 404
        mockMvc.perform(delete("/api/skills/sql-review").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("deleted"));

        MvcResult afterDeleteList = mockMvc.perform(get("/api/skills").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(
                0,
                objectMapper
                        .readTree(afterDeleteList.getResponse().getContentAsString())
                        .get("total")
                        .asInt());

        mockMvc.perform(delete("/api/skills/sql-review").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isNotFound());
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
}
