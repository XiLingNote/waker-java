package com.waker.runtime.employee;

import java.util.List;
import java.util.Optional;

/**
 * Registry/provider contract for Waker digital employee definitions.
 * S02 provides an in-memory implementation with built-in personas; S04/S08 can back this contract with PostgreSQL.
 */
public interface DigitalEmployeeRegistry {

    String DEFAULT_EMPLOYEE_ID = "general-assistant";

    List<DigitalEmployeeProfile> findAll();

    List<DigitalEmployeeProfile> findEnabled();

    Optional<DigitalEmployeeProfile> findById(String employeeId);

    DigitalEmployeeProfile save(DigitalEmployeeProfile profile);

    boolean deleteById(String employeeId);

    default String defaultEmployeeId() {
        return DEFAULT_EMPLOYEE_ID;
    }
}
