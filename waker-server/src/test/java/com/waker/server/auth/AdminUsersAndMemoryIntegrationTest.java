package com.waker.server.auth;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.storage.memory.JdbcMemoryRepository;
import com.waker.storage.memory.MemoryRepository;
import com.waker.storage.user.JdbcUserRepository;
import com.waker.storage.user.UserRecord;
import com.waker.storage.user.UserRepository;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:waker_admin_mem_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=admin-memory-integration-test-secret-32bytes",
            "waker.auth.allow-registration=true",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-admin-mem-it-ws",
            "waker.runtime.default-model=test-model",
            "waker.runtime.state-store.type=memory",
            "waker.runtime.studio.enabled=false",
            "waker.proactive.scheduler-enabled=false"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminUsersAndMemoryIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MemoryRepository memoryRepository;

    @Autowired
    private PasswordHasher passwordHasher;

    @Test
    void adminUsersManagementAndMemoryExportImportClearWorkEndToEnd() throws Exception {
        assertInstanceOf(JdbcUserRepository.class, userRepository);
        assertInstanceOf(JdbcMemoryRepository.class, memoryRepository);

        // 1. Initialize admin & register regular user
        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                "{\"username\":\"rootadmin\",\"email\":\"root@local\",\"password\":\"AdminPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode initJson = objectMapper.readTree(initRes.getResponse().getContentAsString());
        String adminToken = initJson.get("access_token").asText();
        String adminId = initJson.get("user").get("id").asText();

        MvcResult regRes = mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"username\":\"member1\",\"email\":\"member1@local\",\"password\":\"MemberPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode regJson = objectMapper.readTree(regRes.getResponse().getContentAsString());
        String memberToken = regJson.get("access_token").asText();
        String memberId = regJson.get("user").get("id").asText();

        // 2. Non-admin is forbidden from all /api/admin/users endpoints
        mockMvc.perform(get("/api/admin/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + memberToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/users/" + adminId + "/disable")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + memberToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/users/" + memberId + "/enable")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + memberToken))
                .andExpect(status().isForbidden());

        // 3. Admin lists users
        mockMvc.perform(get("/api/admin/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.users", hasSize(2)))
                .andExpect(jsonPath("$.users[0].username").value("rootadmin"))
                .andExpect(jsonPath("$.users[0].is_active").value(true));

        // 4. Admin cannot disable self
        mockMvc.perform(post("/api/admin/users/" + adminId + "/disable")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"));

        // 5. Add a second admin, disable it, and ensure last-active-admin protection works
        Instant now = Instant.now();
        String secondAdminId = UUID.randomUUID().toString();
        userRepository.create(new UserRecord(
                secondAdminId,
                "admin2",
                "admin2@local",
                passwordHasher.hash("Admin2Pass123!"),
                "admin",
                true,
                1,
                "{}",
                now,
                now));
        mockMvc.perform(post("/api/admin/users/" + secondAdminId + "/disable")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.is_active").value(false))
                .andExpect(jsonPath("$.disabled").value(true));
        assertEquals(1, userRepository.countActiveAdmins());

        // 6. Disable regular user -> old JWT immediately invalidated (401) and remains invalid even after re-enable
        mockMvc.perform(post("/api/admin/users/" + memberId + "/disable")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.is_active").value(false));

        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + memberToken))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/admin/users/" + memberId + "/enable")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.is_active").value(true));

        // Old token before disable must still be rejected due to bumped token_version
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + memberToken))
                .andExpect(status().isUnauthorized());

        // Re-login issues a fresh valid token
        MvcResult reloginRes = mockMvc.perform(post("/api/auth/login/local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"member1\",\"password\":\"MemberPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String freshMemberToken = objectMapper
                .readTree(reloginRes.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        // 7. Memory export / import (merge & replace + validation) / clear
        mockMvc.perform(
                        post("/api/memory")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"agent_name\":\"default\",\"fact_text\":\"Use Simplified Chinese in replies\",\"confidence\":0.92}"))
                .andExpect(status().isOk());
        mockMvc.perform(
                        post("/api/memory")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"agent_name\":\"coder\",\"fact_text\":\"Never use synchronized with virtual threads\",\"confidence\":0.95}"))
                .andExpect(status().isOk());
        mockMvc.perform(
                        post("/api/memory")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + freshMemberToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"agent_name\":\"default\",\"fact_text\":\"Member private memory\",\"confidence\":0.88}"))
                .andExpect(status().isOk());

        // Export admin global memories across all agents
        MvcResult exportRes = mockMvc.perform(
                        get("/api/memory/export").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.items", hasSize(2)))
                .andReturn();
        assertEquals(
                2,
                objectMapper
                        .readTree(exportRes.getResponse().getContentAsString())
                        .get("count")
                        .asInt());

        // Validation error (secret & invalid mode) fails without deleting existing items
        mockMvc.perform(post("/api/memory/import")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"invalid\",\"items\":[{\"fact_text\":\"ok\"}]}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(
                        post("/api/memory/import")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"mode\":\"replace\",\"items\":[{\"fact_text\":\"API key sk-live-secret123456789\"}]}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/memory/export").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(2));

        // Merge import
        mockMvc.perform(
                        post("/api/memory/import")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "mode": "merge",
                                  "items": [
                                    {"agent_name": "researcher", "fact_text": "Always cite primary sources", "confidence": 0.9}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("merge"))
                .andExpect(jsonPath("$.deleted_count").value(0))
                .andExpect(jsonPath("$.imported_count").value(1))
                .andExpect(jsonPath("$.total_count").value(3));

        // Replace import
        mockMvc.perform(
                        post("/api/memory/import")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "mode": "replace",
                                  "items": [
                                    {"agent_name": "default", "fact_text": "Restored backup fact 1", "confidence": 0.9},
                                    {"agent_name": "coder", "fact_text": "Restored backup fact 2", "confidence": 0.85}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("replace"))
                .andExpect(jsonPath("$.deleted_count").value(3))
                .andExpect(jsonPath("$.imported_count").value(2))
                .andExpect(jsonPath("$.total_count").value(2));

        // Clear all admin global memories -> member memories remain intact
        mockMvc.perform(delete("/api/memory").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("cleared"))
                .andExpect(jsonPath("$.deleted_count").value(2));

        mockMvc.perform(get("/api/memory/export").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(0));

        mockMvc.perform(get("/api/memory/export").header(HttpHeaders.AUTHORIZATION, "Bearer " + freshMemberToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1));
    }
}
