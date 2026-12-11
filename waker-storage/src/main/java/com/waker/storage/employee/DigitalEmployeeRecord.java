package com.waker.storage.employee;

import java.time.Instant;

/**
 * Persistent digital employee row from {@code digital_employees}.
 */
public record DigitalEmployeeRecord(
        String employeeId,
        String employeeNo,
        String name,
        String role,
        String department,
        String systemPrompt,
        String model,
        String skillsJson,
        String allowedToolsJson,
        String interruptOnJson,
        String workspaceDir,
        int maxSteps,
        boolean enabled,
        boolean isDefault,
        String metadataJson,
        Instant createdAt,
        Instant updatedAt) {}
