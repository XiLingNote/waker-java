package com.waker.server.employee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agui.registry.AguiAgentRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:waker_s08_emp_jdbc;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=s08-emp-jdbc-test-secret-key-32bytes",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-emp-jdbc-rt-${random.uuid}",
            "waker.runtime.skills.shared-root=${java.io.tmpdir}/waker-emp-jdbc-skills-${random.uuid}",
            "waker.workspace.data-dir=${java.io.tmpdir}/waker-emp-jdbc-ws-${random.uuid}"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DigitalEmployeeJdbcIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AguiAgentRegistry aguiAgentRegistry;

    @Test
    void persistsEmployeesAndExtendedMetadataInDatabaseAndSyncsAgui() throws Exception {
        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"empadmin\",\"email\":\"emp@local\",\"password\":\"StrongEmp1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String auth = "Bearer "
                + objectMapper
                        .readTree(initRes.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        // Create with camelCase fields -> persisted in digital_employees
        mockMvc.perform(
                        post("/api/employees")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "employeeId": "sec-reviewer",
                                  "employeeNo": "EMP-9001",
                                  "name": "Security Reviewer",
                                  "role": "AppSec Specialist",
                                  "department": "Security",
                                  "systemPrompt": "Review PRs for vulnerabilities.",
                                  "allowedTools": ["filesystem"],
                                  "interruptOn": ["filesystem"],
                                  "maxSteps": 15
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.employee_id").value("sec-reviewer"))
                .andExpect(jsonPath("$.employee_no").value("EMP-9001"))
                .andExpect(jsonPath("$.department").value("Security"))
                .andExpect(jsonPath("$.max_steps").value(15));

        assertEquals(4, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM digital_employees", Integer.class));
        assertTrue(aguiAgentRegistry.hasAgent("sec-reviewer"));

        // Duplicate employee_no rejected with 409 Conflict
        mockMvc.perform(post("/api/employees")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"employee_id\":\"another-emp\",\"employee_no\":\"EMP-9001\",\"name\":\"Dup\"}"))
                .andExpect(status().isConflict());

        // PUT updates full fields and DB row reflects changes
        mockMvc.perform(
                        put("/api/employees/sec-reviewer")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "name": "Security Reviewer Lead",
                                  "department": "InfoSec",
                                  "max_steps": 20,
                                  "skills": ["code-audit"]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Security Reviewer Lead"))
                .andExpect(jsonPath("$.department").value("InfoSec"))
                .andExpect(jsonPath("$.max_steps").value(20));

        assertEquals(
                "InfoSec",
                jdbcTemplate.queryForObject(
                        "SELECT department FROM digital_employees WHERE employee_id = ?",
                        String.class,
                        "sec-reviewer"));

        // Delete removes from DB and AG-UI
        mockMvc.perform(delete("/api/employees/sec-reviewer").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
        assertFalse(aguiAgentRegistry.hasAgent("sec-reviewer"));
        mockMvc.perform(get("/api/employees/sec-reviewer").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
    }
}
