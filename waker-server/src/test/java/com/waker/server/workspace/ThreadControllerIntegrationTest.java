package com.waker.server.workspace;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.runtime.agent.ThreadGoalProvider;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "waker.workspace.data-dir=${java.io.tmpdir}/waker-threads-ws-${random.uuid}",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-threads-rt-${random.uuid}",
            "waker.runtime.skills.shared-root=${java.io.tmpdir}/waker-threads-skills-${random.uuid}"
        })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ThreadControllerIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentStateStore agentStateStore;

    @Autowired
    private ThreadGoalProvider threadGoalProvider;

    @Test
    void supportsThreadUpsertFilterSortRenameProjectBindingDeleteAndUserIsolation() throws Exception {
        // 1. Unauthenticated access must be rejected
        mockMvc.perform(get("/api/threads")).andExpect(status().isUnauthorized());

        // 2. Initialize alice (admin) and register bob (secondary user)
        MvcResult aliceInit = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"email\":\"alice@local\",\"password\":\"StrongPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String aliceToken = objectMapper
                .readTree(aliceInit.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        MvcResult bobReg = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"email\":\"bob@local\",\"password\":\"StrongPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String bobToken = objectMapper
                .readTree(bobReg.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        // 3. Create a project owned by alice
        MvcResult projRes = mockMvc.perform(post("/api/projects")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"AI Research\",\"description\":\"Benchmarking\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String projectId = objectMapper
                .readTree(projRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        // 4. Upsert two threads for alice
        mockMvc.perform(put("/api/threads/thr-alpha")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                """
                                {
                                  "title": "Market Landscape",
                                  "employee_id": "research-analyst",
                                  "project_id": "%s",
                                  "last_message_preview": "Initial competitor summary"
                                }
                                """
                                        .formatted(projectId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.thread_id").value("thr-alpha"))
                .andExpect(jsonPath("$.title").value("Market Landscape"))
                .andExpect(jsonPath("$.employee_id").value("research-analyst"))
                .andExpect(jsonPath("$.project_id").value(projectId))
                .andExpect(jsonPath("$.last_message_preview").value("Initial competitor summary"));

        Thread.sleep(15L);

        mockMvc.perform(
                        put("/api/threads/thr-beta")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "title": "Incident Postmortem",
                                  "employee_id": "ops-oncall",
                                  "last_message_preview": "Latency spike root cause"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.thread_id").value("thr-beta"))
                .andExpect(jsonPath("$.project_id").value(nullValue()));

        // 5. List threads ordered by updated_at DESC
        mockMvc.perform(get("/api/threads").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.threads", hasSize(2)))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-beta"))
                .andExpect(jsonPath("$.threads[1].thread_id").value("thr-alpha"));

        // 6. Filter by project_id and keyword q
        mockMvc.perform(get("/api/threads")
                        .param("project_id", projectId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-alpha"));

        mockMvc.perform(get("/api/threads")
                        .param("q", "competitor")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-alpha"));

        // 7. Partial rename keeps project_id & employee_id intact and bumps updated_at
        Thread.sleep(15L);
        mockMvc.perform(put("/api/threads/thr-alpha")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Q4 Market Landscape\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Q4 Market Landscape"))
                .andExpect(jsonPath("$.project_id").value(projectId))
                .andExpect(jsonPath("$.employee_id").value("research-analyst"))
                .andExpect(jsonPath("$.last_message_preview").value("Initial competitor summary"));

        mockMvc.perform(get("/api/threads").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-alpha"));

        // 8. Explicit empty project_id unbinds project
        mockMvc.perform(put("/api/threads/thr-alpha")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"project_id\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.project_id").value(nullValue()));

        // 9. Per-user isolation: bob cannot list, overwrite, or delete alice's threads
        mockMvc.perform(get("/api/threads").header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(0));

        mockMvc.perform(put("/api/threads/thr-alpha")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Hijack\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/threads/thr-alpha").header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isNotFound());

        // 10. Alice deletes her own thread
        mockMvc.perform(delete("/api/threads/thr-alpha").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true))
                .andExpect(jsonPath("$.thread_id").value("thr-alpha"));

        mockMvc.perform(delete("/api/threads/thr-alpha").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/threads").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-beta"));
    }

    @Test
    void supportsPinArchiveFilteringGoalCrudValidationAndContextCompaction() throws Exception {
        MvcResult aliceLogin = mockMvc.perform(post("/api/auth/login/local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"StrongPass123!\"}"))
                .andReturn();
        String aliceToken;
        String aliceUserId;
        if (aliceLogin.getResponse().getStatus() == 200) {
            var node = objectMapper.readTree(aliceLogin.getResponse().getContentAsString());
            aliceToken = node.get("access_token").asText();
            aliceUserId = node.get("user").get("id").asText();
        } else {
            MvcResult aliceInit = mockMvc.perform(post("/api/auth/initialize")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                    "{\"username\":\"alice\",\"email\":\"alice@local\",\"password\":\"StrongPass123!\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            var node = objectMapper.readTree(aliceInit.getResponse().getContentAsString());
            aliceToken = node.get("access_token").asText();
            aliceUserId = node.get("user").get("id").asText();
        }

        MvcResult bobLogin = mockMvc.perform(post("/api/auth/login/local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"StrongPass123!\"}"))
                .andReturn();
        String bobToken;
        if (bobLogin.getResponse().getStatus() == 200) {
            bobToken = objectMapper
                    .readTree(bobLogin.getResponse().getContentAsString())
                    .get("access_token")
                    .asText();
        } else {
            MvcResult bobReg = mockMvc.perform(post("/api/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"bob\",\"email\":\"bob@local\",\"password\":\"StrongPass123!\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            bobToken = objectMapper
                    .readTree(bobReg.getResponse().getContentAsString())
                    .get("access_token")
                    .asText();
        }

        // Create three threads under a dedicated project so existing test data cannot interfere
        MvcResult projRes = mockMvc.perform(post("/api/projects")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Lifecycle Test\",\"description\":\"Pin/Archive/Goal/Compact\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String projectId = objectMapper
                .readTree(projRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        mockMvc.perform(put("/api/threads/thr-life-1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Oldest Thread\",\"project_id\":\"" + projectId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(false))
                .andExpect(jsonPath("$.archived").value(false));

        Thread.sleep(15L);
        mockMvc.perform(put("/api/threads/thr-life-2")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Middle Thread\",\"project_id\":\"" + projectId + "\"}"))
                .andExpect(status().isOk());

        Thread.sleep(15L);
        mockMvc.perform(put("/api/threads/thr-life-3")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Newest Thread\",\"project_id\":\"" + projectId + "\"}"))
                .andExpect(status().isOk());

        // 1. Pin oldest thread -> must appear first even when another thread is updated later
        mockMvc.perform(post("/api/threads/thr-life-1/pin")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(true));

        Thread.sleep(15L);
        mockMvc.perform(put("/api/threads/thr-life-3")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Newest Thread Updated\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/threads")
                        .param("project_id", projectId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(3))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-life-1"))
                .andExpect(jsonPath("$.threads[0].pinned").value(true))
                .andExpect(jsonPath("$.threads[1].thread_id").value("thr-life-3"))
                .andExpect(jsonPath("$.threads[2].thread_id").value("thr-life-2"));

        // 2. Archive thr-life-2 -> excluded by default, returned with include_archived=true or archived_only=true
        mockMvc.perform(post("/api/threads/thr-life-2/archive")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.archived").value(true));

        mockMvc.perform(get("/api/threads")
                        .param("project_id", projectId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-life-1"))
                .andExpect(jsonPath("$.threads[1].thread_id").value("thr-life-3"));

        mockMvc.perform(get("/api/threads")
                        .param("project_id", projectId)
                        .param("include_archived", "true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(3));

        mockMvc.perform(get("/api/threads")
                        .param("project_id", projectId)
                        .param("archived_only", "true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-life-2"));

        // Unarchive & unpin
        mockMvc.perform(post("/api/threads/thr-life-2/unarchive")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.archived").value(false));

        mockMvc.perform(post("/api/threads/thr-life-1/unpin")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(false));

        // 3. Goal CRUD + validation + ThreadGoalProvider integration + user isolation
        mockMvc.perform(get("/api/threads/thr-life-1/goal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.objective").value(nullValue()));

        // Blank goal rejected
        mockMvc.perform(put("/api/threads/thr-life-1/goal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"objective\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // Over 4000 chars rejected
        String tooLongGoal = "a".repeat(4001);
        mockMvc.perform(put("/api/threads/thr-life-1/goal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("objective", tooLongGoal))))
                .andExpect(status().isBadRequest());

        // Valid goal persisted
        String validObjective = "输出包含竞品定价、SLA 与迁移步骤的完整架构评审文档";
        mockMvc.perform(put("/api/threads/thr-life-1/goal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("objective", validObjective))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.objective").value(validObjective))
                .andExpect(jsonPath("$.goal.objective").value(validObjective));

        mockMvc.perform(get("/api/threads/thr-life-1/goal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.objective").value(validObjective));

        assertEquals(
                validObjective,
                threadGoalProvider
                        .resolveActiveGoalObjective("thr-life-1", aliceUserId)
                        .orElse(""));

        // Cross-user isolation on goal & compact
        mockMvc.perform(get("/api/threads/thr-life-1/goal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(put("/api/threads/thr-life-1/goal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"objective\":\"hijack\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/threads/thr-life-1/compact")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isNotFound());

        // Clear goal
        mockMvc.perform(delete("/api/threads/thr-life-1/goal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(true))
                .andExpect(jsonPath("$.active").value(false));

        assertTrue(threadGoalProvider
                .resolveActiveGoalObjective("thr-life-1", aliceUserId)
                .isEmpty());

        // 4. Context compaction with AgentStateStore messages (including tool boundary preservation)
        List<Msg> history = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            MsgRole role = (i % 2 == 1) ? MsgRole.USER : MsgRole.ASSISTANT;
            history.add(Msg.builder()
                    .id("msg-" + i)
                    .role(role)
                    .textContent("Turn message content #" + i)
                    .build());
        }
        AgentState initialState = AgentState.builder()
                .sessionId("thr-life-1")
                .userId(aliceUserId)
                .context(history)
                .build();
        agentStateStore.save(aliceUserId, "thr-life-1", "agent_state", initialState);

        mockMvc.perform(post("/api/threads/thr-life-1/compact")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"keep_recent\":4,\"focus\":\"保留架构决策\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.compacted").value(true))
                .andExpect(jsonPath("$.state_trimmed").value(true))
                .andExpect(jsonPath("$.original_messages").value(10))
                .andExpect(jsonPath("$.retained_messages").value(4))
                .andExpect(jsonPath("$.removed_messages").value(6))
                .andExpect(jsonPath("$.compact_count").value(1))
                .andExpect(jsonPath("$.summary").value(containsString("保留架构决策")));

        AgentState afterCompact = agentStateStore
                .get(aliceUserId, "thr-life-1", "agent_state", AgentState.class)
                .orElseThrow();
        assertEquals(4, afterCompact.getContext().size());
        assertEquals("msg-7", afterCompact.getContext().get(0).getId());
        assertNotNull(afterCompact.getSummary());
        assertTrue(afterCompact.getSummary().contains("Turn message content #1"));

        // Verify compact metadata reflected in thread list (thr-life-1 was updated most recently)
        mockMvc.perform(get("/api/threads")
                        .param("project_id", projectId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-life-1"))
                .andExpect(jsonPath("$.threads[0].compact_count").value(1));
    }
}
