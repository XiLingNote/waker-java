package com.waker.storage.employee;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for Waker digital employees ({@code digital_employees}).
 */
public interface DigitalEmployeeRepository {

    long countAll();

    void create(DigitalEmployeeRecord record);

    void upsert(DigitalEmployeeRecord record);

    Optional<DigitalEmployeeRecord> findById(String employeeId);

    Optional<DigitalEmployeeRecord> findByEmployeeNo(String employeeNo);

    Optional<DigitalEmployeeRecord> findDefault();

    List<DigitalEmployeeRecord> listAll();

    List<DigitalEmployeeRecord> listEnabled();

    int updateEnabled(String employeeId, boolean enabled);

    int deleteById(String employeeId);
}
