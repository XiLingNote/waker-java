package com.waker.storage.employee;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / JDBC implementation of {@link DigitalEmployeeRepository}.
 */
public class JdbcDigitalEmployeeRepository implements DigitalEmployeeRepository {

    private static final RowMapper<DigitalEmployeeRecord> ROW_MAPPER = JdbcDigitalEmployeeRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcDigitalEmployeeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public long countAll() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM digital_employees", Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public void create(DigitalEmployeeRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.employeeId(), "record.employeeId must not be null");
        Objects.requireNonNull(record.employeeNo(), "record.employeeNo must not be null");
        Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
        Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO digital_employees (
                        employee_id, employee_no, name, role, department, system_prompt, model,
                        skills_json, allowed_tools_json, interrupt_on_json, workspace_dir,
                        max_steps, enabled, is_default, metadata_json, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    record.employeeId(),
                    record.employeeNo(),
                    record.name(),
                    nonNull(record.role(), ""),
                    nonNull(record.department(), ""),
                    nonNull(record.systemPrompt(), ""),
                    record.model(),
                    nonNull(record.skillsJson(), "[]"),
                    nonNull(record.allowedToolsJson(), "[]"),
                    nonNull(record.interruptOnJson(), "[]"),
                    record.workspaceDir(),
                    record.maxSteps() > 0 ? record.maxSteps() : 12,
                    record.enabled(),
                    record.isDefault(),
                    nonNull(record.metadataJson(), "{}"),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(
                    ErrorCode.CONFLICT,
                    "Digital employee already exists (employeeId=" + record.employeeId() + " or employeeNo="
                            + record.employeeNo() + ")",
                    ex);
        }
    }

    @Override
    public void upsert(DigitalEmployeeRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.employeeId(), "record.employeeId must not be null");
        Instant now = Instant.now();
        try {
            int updated = jdbcTemplate.update(
                    """
                    UPDATE digital_employees
                    SET employee_no = ?, name = ?, role = ?, department = ?, system_prompt = ?,
                        model = ?, skills_json = ?, allowed_tools_json = ?, interrupt_on_json = ?,
                        workspace_dir = ?, max_steps = ?, enabled = ?, is_default = ?,
                        metadata_json = ?, updated_at = ?
                    WHERE employee_id = ?
                    """,
                    record.employeeNo(),
                    record.name(),
                    nonNull(record.role(), ""),
                    nonNull(record.department(), ""),
                    nonNull(record.systemPrompt(), ""),
                    record.model(),
                    nonNull(record.skillsJson(), "[]"),
                    nonNull(record.allowedToolsJson(), "[]"),
                    nonNull(record.interruptOnJson(), "[]"),
                    record.workspaceDir(),
                    record.maxSteps() > 0 ? record.maxSteps() : 12,
                    record.enabled(),
                    record.isDefault(),
                    nonNull(record.metadataJson(), "{}"),
                    Timestamp.from(now),
                    record.employeeId());
            if (updated == 0) {
                create(record);
            }
        } catch (DuplicateKeyException ex) {
            throw new WakerException(
                    ErrorCode.CONFLICT, "Digital employee number already exists: " + record.employeeNo(), ex);
        }
    }

    @Override
    public Optional<DigitalEmployeeRecord> findById(String employeeId) {
        if (employeeId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query("SELECT * FROM digital_employees WHERE employee_id = ?", ROW_MAPPER, employeeId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<DigitalEmployeeRecord> findByEmployeeNo(String employeeNo) {
        if (employeeNo == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query("SELECT * FROM digital_employees WHERE employee_no = ?", ROW_MAPPER, employeeNo)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<DigitalEmployeeRecord> findDefault() {
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM digital_employees
                        WHERE is_default = TRUE AND enabled = TRUE
                        ORDER BY employee_id ASC
                        LIMIT 1
                        """,
                        ROW_MAPPER)
                .stream()
                .findFirst();
    }

    @Override
    public List<DigitalEmployeeRecord> listAll() {
        return jdbcTemplate.query("SELECT * FROM digital_employees ORDER BY employee_id ASC", ROW_MAPPER);
    }

    @Override
    public List<DigitalEmployeeRecord> listEnabled() {
        return jdbcTemplate.query(
                "SELECT * FROM digital_employees WHERE enabled = TRUE ORDER BY employee_id ASC", ROW_MAPPER);
    }

    @Override
    public int updateEnabled(String employeeId, boolean enabled) {
        if (employeeId == null) {
            return 0;
        }
        return jdbcTemplate.update(
                "UPDATE digital_employees SET enabled = ?, updated_at = ? WHERE employee_id = ?",
                enabled,
                Timestamp.from(Instant.now()),
                employeeId);
    }

    @Override
    public int deleteById(String employeeId) {
        if (employeeId == null) {
            return 0;
        }
        return jdbcTemplate.update("DELETE FROM digital_employees WHERE employee_id = ?", employeeId);
    }

    private static DigitalEmployeeRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new DigitalEmployeeRecord(
                rs.getString("employee_id"),
                rs.getString("employee_no"),
                rs.getString("name"),
                rs.getString("role"),
                rs.getString("department"),
                rs.getString("system_prompt"),
                rs.getString("model"),
                rs.getString("skills_json"),
                rs.getString("allowed_tools_json"),
                rs.getString("interrupt_on_json"),
                rs.getString("workspace_dir"),
                rs.getInt("max_steps"),
                rs.getBoolean("enabled"),
                rs.getBoolean("is_default"),
                rs.getString("metadata_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static String nonNull(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
