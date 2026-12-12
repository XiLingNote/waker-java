package com.waker.runtime.employee;

import com.waker.common.error.WakerException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Immutable runtime specification of a Waker digital employee.
 */
public record DigitalEmployeeProfile(
        String employeeId,
        String name,
        String role,
        String systemPrompt,
        String model,
        List<String> skills,
        List<String> allowedTools,
        String workspaceDir,
        boolean enabled,
        int maxSteps,
        List<String> interruptOn) {

    public static final int DEFAULT_MAX_STEPS = 12;
    private static final Pattern VALID_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$");

    public DigitalEmployeeProfile(
            String employeeId,
            String name,
            String role,
            String systemPrompt,
            String model,
            List<String> skills,
            List<String> allowedTools,
            String workspaceDir,
            boolean enabled) {
        this(
                employeeId,
                name,
                role,
                systemPrompt,
                model,
                skills,
                allowedTools,
                workspaceDir,
                enabled,
                DEFAULT_MAX_STEPS,
                List.of());
    }

    public DigitalEmployeeProfile {
        if (employeeId == null || !VALID_ID_PATTERN.matcher(employeeId.trim()).matches()) {
            throw new WakerException(
                    "INVALID_EMPLOYEE_ID",
                    "employeeId must match " + VALID_ID_PATTERN.pattern() + ", got: " + employeeId);
        }
        employeeId = employeeId.trim();
        name = (name == null || name.isBlank()) ? employeeId : name.trim();
        role = (role == null || role.isBlank()) ? "Digital Employee" : role.trim();
        systemPrompt = systemPrompt == null ? "" : systemPrompt.trim();
        model = (model == null || model.isBlank()) ? null : model.trim();
        skills = sanitizeList(skills);
        allowedTools = sanitizeList(allowedTools);
        workspaceDir = (workspaceDir == null || workspaceDir.isBlank()) ? null : workspaceDir.trim();
        maxSteps = maxSteps > 0 ? Math.min(maxSteps, 100) : DEFAULT_MAX_STEPS;
        interruptOn = sanitizeList(interruptOn);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder()
                .employeeId(employeeId)
                .name(name)
                .role(role)
                .systemPrompt(systemPrompt)
                .model(model)
                .skills(skills)
                .allowedTools(allowedTools)
                .workspaceDir(workspaceDir)
                .enabled(enabled)
                .maxSteps(maxSteps)
                .interruptOn(interruptOn);
    }

    private static List<String> sanitizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> deduplicated = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                deduplicated.add(value.trim());
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(deduplicated));
    }

    public static final class Builder {
        private String employeeId;
        private String name;
        private String role;
        private String systemPrompt;
        private String model;
        private List<String> skills = List.of();
        private List<String> allowedTools = List.of();
        private String workspaceDir;
        private boolean enabled = true;
        private int maxSteps = DEFAULT_MAX_STEPS;
        private List<String> interruptOn = List.of();

        public Builder employeeId(String employeeId) {
            this.employeeId = employeeId;
            return this;
        }

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder role(String role) {
            this.role = role;
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder model(String model) {
            this.model = model;
            return this;
        }

        public Builder skills(List<String> skills) {
            this.skills = skills == null ? List.of() : List.copyOf(skills);
            return this;
        }

        public Builder allowedTools(List<String> allowedTools) {
            this.allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
            return this;
        }

        public Builder workspaceDir(String workspaceDir) {
            this.workspaceDir = workspaceDir;
            return this;
        }

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder maxSteps(int maxSteps) {
            this.maxSteps = maxSteps;
            return this;
        }

        public Builder interruptOn(List<String> interruptOn) {
            this.interruptOn = interruptOn == null ? List.of() : List.copyOf(interruptOn);
            return this;
        }

        public DigitalEmployeeProfile build() {
            return new DigitalEmployeeProfile(
                    employeeId,
                    name,
                    role,
                    systemPrompt,
                    model,
                    skills,
                    allowedTools,
                    workspaceDir,
                    enabled,
                    maxSteps,
                    interruptOn);
        }
    }
}
