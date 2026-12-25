package com.waker.server.employee;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for digital employee lifecycle management ({@code /api/employees}),
 * synchronized in real time with {@code DigitalEmployeeAgentFactory} and AG-UI routing.
 */
@RestController
@RequestMapping("/api/employees")
public final class DigitalEmployeeController {

    private final DigitalEmployeeService employeeService;

    public DigitalEmployeeController(DigitalEmployeeService employeeService) {
        this.employeeService = Objects.requireNonNull(employeeService, "employeeService must not be null");
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestParam(name = "enabled", required = false) Boolean enabled,
            @RequestParam(name = "status", required = false) String status) {
        AuthContext.requireCurrent();
        List<Map<String, Object>> employees = employeeService.list(enabled, status).stream()
                .map(DigitalEmployeeController::toResponse)
                .toList();
        return Map.of("employees", employees, "total", employees.size());
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody CreateEmployeeRequest request) {
        requireAdmin();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        DigitalEmployeeService.EmployeeView created = employeeService.create(new DigitalEmployeeService.CreateCommand(
                request.employeeId(),
                request.name(),
                request.role(),
                request.systemPrompt(),
                request.model(),
                request.skills(),
                request.allowedTools(),
                request.workspaceDir(),
                request.enabled(),
                request.status(),
                request.employeeNo(),
                request.department(),
                request.interruptOn(),
                request.maxSteps(),
                request.bible(),
                request.metadata()));
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(created));
    }

    @GetMapping("/{employeeId}")
    public Map<String, Object> get(@PathVariable("employeeId") String employeeId) {
        AuthContext.requireCurrent();
        return toResponse(employeeService.get(employeeId));
    }

    @PatchMapping("/{employeeId}")
    public Map<String, Object> patch(
            @PathVariable("employeeId") String employeeId,
            @RequestBody(required = false) UpdateEmployeeRequest request) {
        requireAdmin();
        return updateInternal(employeeId, request);
    }

    @PutMapping("/{employeeId}")
    public Map<String, Object> put(
            @PathVariable("employeeId") String employeeId,
            @RequestBody(required = false) UpdateEmployeeRequest request) {
        requireAdmin();
        return updateInternal(employeeId, request);
    }

    @PostMapping("/{employeeId}/enable")
    public Map<String, Object> enable(@PathVariable("employeeId") String employeeId) {
        requireAdmin();
        return toResponse(employeeService.setEnabled(employeeId, true));
    }

    @PostMapping("/{employeeId}/disable")
    public Map<String, Object> disable(@PathVariable("employeeId") String employeeId) {
        requireAdmin();
        return toResponse(employeeService.setEnabled(employeeId, false));
    }

    @PutMapping("/{employeeId}/policy")
    public Map<String, Object> updatePolicy(
            @PathVariable("employeeId") String employeeId, @RequestBody(required = false) UpdatePolicyRequest request) {
        requireAdmin();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Policy request body is required");
        }
        DigitalEmployeeService.EmployeeView updated = employeeService.updatePolicy(
                employeeId,
                new DigitalEmployeeService.PolicyCommand(
                        request.skills(),
                        request.allowedTools(),
                        request.interruptOn(),
                        request.model(),
                        request.enabled(),
                        request.status(),
                        request.maxSteps()));
        return toResponse(updated);
    }

    @DeleteMapping("/{employeeId}")
    public Map<String, Object> delete(@PathVariable("employeeId") String employeeId) {
        requireAdmin();
        employeeService.delete(employeeId);
        return Map.of("employee_id", employeeId, "deleted", true, "status", "deleted");
    }

    private static AuthenticatedUser requireAdmin() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (!user.isAdmin()) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN, "Admin privileges required to modify global digital employees");
        }
        return user;
    }

    private Map<String, Object> updateInternal(String employeeId, UpdateEmployeeRequest request) {
        if (request == null) {
            return toResponse(employeeService.get(employeeId));
        }
        DigitalEmployeeService.EmployeeView updated = employeeService.update(
                employeeId,
                new DigitalEmployeeService.UpdateCommand(
                        request.name(),
                        request.role(),
                        request.systemPrompt(),
                        request.bible(),
                        request.model(),
                        request.skills(),
                        request.allowedTools(),
                        request.workspaceDir(),
                        request.enabled(),
                        request.status(),
                        request.employeeNo(),
                        request.department(),
                        request.interruptOn(),
                        request.maxSteps(),
                        request.metadata()));
        return toResponse(updated);
    }

    private static Map<String, Object> toResponse(DigitalEmployeeService.EmployeeView view) {
        DigitalEmployeeProfile p = view.profile();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("employee_id", p.employeeId());
        map.put("id", p.employeeId());
        map.put("employee_no", view.employeeNo());
        map.put("name", p.name());
        map.put("role", p.role());
        map.put("department", view.department());
        map.put("system_prompt", p.systemPrompt());
        map.put("model", p.model());
        map.put("skills", p.skills());
        map.put("allowed_tools", p.allowedTools());
        map.put("interrupt_on", view.interruptOn());
        map.put("workspace_dir", p.workspaceDir());
        map.put("max_steps", view.maxSteps());
        map.put("enabled", p.enabled());
        map.put("status", p.enabled() ? "active" : "disabled");
        map.put("is_default", view.isDefault());
        map.put("agui_endpoint", "/agui/run/" + p.employeeId());
        map.put("metadata", view.metadata());
        return map;
    }

    public record CreateEmployeeRequest(
            @JsonProperty("employee_id") @JsonAlias({"id", "employeeId"}) String employeeId,
            String name,
            String role,
            @JsonProperty("system_prompt") @JsonAlias("systemPrompt") String systemPrompt,
            String model,
            List<String> skills,
            @JsonProperty("allowed_tools") @JsonAlias("allowedTools") List<String> allowedTools,
            @JsonProperty("workspace_dir") @JsonAlias("workspaceDir") String workspaceDir,
            Boolean enabled,
            String status,
            @JsonProperty("employee_no") @JsonAlias("employeeNo") String employeeNo,
            String department,
            @JsonProperty("interrupt_on") @JsonAlias("interruptOn") List<String> interruptOn,
            @JsonProperty("max_steps") @JsonAlias("maxSteps") Integer maxSteps,
            Map<String, Object> bible,
            Map<String, Object> metadata) {}

    public record UpdateEmployeeRequest(
            String name,
            String role,
            @JsonProperty("system_prompt") @JsonAlias("systemPrompt") String systemPrompt,
            Map<String, Object> bible,
            String model,
            List<String> skills,
            @JsonProperty("allowed_tools") @JsonAlias("allowedTools") List<String> allowedTools,
            @JsonProperty("workspace_dir") @JsonAlias("workspaceDir") String workspaceDir,
            Boolean enabled,
            String status,
            @JsonProperty("employee_no") @JsonAlias("employeeNo") String employeeNo,
            String department,
            @JsonProperty("interrupt_on") @JsonAlias("interruptOn") List<String> interruptOn,
            @JsonProperty("max_steps") @JsonAlias("maxSteps") Integer maxSteps,
            Map<String, Object> metadata) {}

    public record UpdatePolicyRequest(
            List<String> skills,
            @JsonProperty("allowed_tools") @JsonAlias("allowedTools") List<String> allowedTools,
            @JsonProperty("interrupt_on") @JsonAlias("interruptOn") List<String> interruptOn,
            String model,
            Boolean enabled,
            String status,
            @JsonProperty("max_steps") @JsonAlias("maxSteps") Integer maxSteps) {}
}
