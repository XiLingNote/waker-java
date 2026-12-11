package com.waker.server.project;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.storage.feedback.JdbcRunFeedbackRepository;
import com.waker.storage.feedback.RunFeedbackRepository;
import com.waker.storage.share.JdbcThreadShareRepository;
import com.waker.storage.share.ThreadShareRepository;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:waker_s08_jdbc_ws;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=s08-jdbc-test-secret-key-minimum-32bytes",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-s08-jdbc-rt-${random.uuid}",
            "waker.runtime.skills.shared-root=${java.io.tmpdir}/waker-s08-jdbc-skills-${random.uuid}",
            "waker.workspace.data-dir=${java.io.tmpdir}/waker-s08-jdbc-ws-${random.uuid}"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkspaceJdbcIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ThreadShareRepository threadShareRepository;

    @Autowired
    private RunFeedbackRepository runFeedbackRepository;

    @Test
    void wiresJdbcShareAndFeedbackRepositoriesAndPersistsWorkspaceDataViaFlywaySchema() throws Exception {
        assertInstanceOf(JdbcThreadShareRepository.class, threadShareRepository);
        assertInstanceOf(JdbcRunFeedbackRepository.class, runFeedbackRepository);

        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"jdbcws\",\"email\":\"jdbcws@local\",\"password\":\"StrongJdbc1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String auth = "Bearer "
                + objectMapper
                        .readTree(initRes.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        // Create project + upload document -> persisted in PostgreSQL-mode tables
        MvcResult projRes = mockMvc.perform(post("/api/projects")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"JDBC Workspace\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String projectId = objectMapper
                .readTree(projRes.getResponse().getContentAsString())
                .get("id")
                .asText();
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM projects", Integer.class));

        MockMultipartFile docFile = new MockMultipartFile(
                "file", "spec.md", "text/markdown", "# JDBC Spec".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/projects/" + projectId + "/documents")
                        .file(docFile)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isCreated());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM project_documents", Integer.class));

        // Direct thread share & feedback without pre-creating thread via ThreadController
        String threadId = "jdbc-direct-thread-1";
        MvcResult shareRes = mockMvc.perform(post("/api/threads/" + threadId + "/shares")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expires_in_seconds\":3600}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode shareJson = objectMapper.readTree(shareRes.getResponse().getContentAsString());
        String shareToken = shareJson.get("share_token").asText();
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM thread_shares", Integer.class));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM threads_meta", Integer.class));

        mockMvc.perform(get("/api/shares/" + shareToken)).andExpect(status().isOk());

        mockMvc.perform(put("/api/threads/" + threadId + "/runs/run-jdbc-1/feedback")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":1,\"comment\":\"Persisted in DB\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rating").value(1));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM run_feedback", Integer.class));

        mockMvc.perform(get("/api/threads/" + threadId + "/runs/run-jdbc-1/feedback")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)));

        mockMvc.perform(delete("/api/projects/" + projectId).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());
    }
}
