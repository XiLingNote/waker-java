package com.waker.server.workspace;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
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

    @Test
    void supportsThreadUpsertFilterSortRenameProjectBindingDeleteAndUserIsolation() throws Exception {
        // 1. Unauthenticated access must be rejected
        mockMvc.perform(get("/api/threads")).andExpect(status().isUnauthorized());

        // 2. Initialize alice (admin) and register bob (secondary user)
        MvcResult aliceInit = mockMvc.perform(
                        post("/api/auth/initialize")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"username\":\"alice\",\"email\":\"alice@local\",\"password\":\"StrongPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String aliceToken = objectMapper
                .readTree(aliceInit.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        MvcResult bobReg = mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"username\":\"bob\",\"email\":\"bob@local\",\"password\":\"StrongPass123!\"}"))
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

        mockMvc.perform(put("/api/threads/thr-beta")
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
}
