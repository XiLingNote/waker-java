package com.waker.runtime.employee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.WakerException;
import java.util.List;
import org.junit.jupiter.api.Test;

class InMemoryDigitalEmployeeRegistryTest {

    @Test
    void seedsDefaultBuiltInDigitalEmployees() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();

        assertEquals("general-assistant", registry.defaultEmployeeId());
        assertEquals(3, registry.findAll().size());
        assertEquals(3, registry.findEnabled().size());
        assertTrue(registry.findById("general-assistant").isPresent());
        assertTrue(registry.findById("research-analyst").isPresent());
        assertTrue(registry.findById("ops-oncall").isPresent());
    }

    @Test
    void supportsSaveDisableFilterAndDelete() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();

        DigitalEmployeeProfile custom = DigitalEmployeeProfile.builder()
                .employeeId("finance-auditor")
                .name("Finance Auditor")
                .role("Compliance & Audit Specialist")
                .systemPrompt("Review expense anomalies.")
                .model("gemini-2.5-pro")
                .skills(List.of("budget-check", "budget-check", " "))
                .allowedTools(List.of("memory", "memory"))
                .enabled(true)
                .build();

        registry.save(custom);
        assertEquals(4, registry.findAll().size());
        assertEquals(List.of("budget-check"), custom.skills());
        assertEquals(List.of("memory"), custom.allowedTools());
        assertThrows(UnsupportedOperationException.class, () -> custom.skills().add("x"));

        registry.save(custom.toBuilder().enabled(false).build());
        assertEquals(4, registry.findAll().size());
        assertEquals(3, registry.findEnabled().size());

        assertTrue(registry.deleteById("finance-auditor"));
        assertFalse(registry.deleteById("finance-auditor"));
        assertTrue(registry.findById("finance-auditor").isEmpty());
    }

    @Test
    void rejectsUnsafeEmployeeIds() {
        WakerException traversal = assertThrows(
                WakerException.class,
                () -> DigitalEmployeeProfile.builder().employeeId("../evil").build());
        assertEquals("INVALID_EMPLOYEE_ID", traversal.code());

        WakerException blank = assertThrows(
                WakerException.class,
                () -> DigitalEmployeeProfile.builder().employeeId("   ").build());
        assertEquals("INVALID_EMPLOYEE_ID", blank.code());
    }
}
