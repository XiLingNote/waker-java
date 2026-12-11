package com.waker.runtime.employee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.storage.employee.DigitalEmployeeRecord;
import com.waker.storage.employee.DigitalEmployeeRepository;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

class PersistentDigitalEmployeeRegistryTest {

    @Test
    void seedsBuiltInEmployeesWhenEmptyAndSupportsCrudPreservingMetadata() {
        StubDigitalEmployeeRepository repo = new StubDigitalEmployeeRepository();
        PersistentDigitalEmployeeRegistry registry = new PersistentDigitalEmployeeRegistry(repo);

        // Auto-seeded 3 default employees
        assertEquals(3, registry.findAll().size());
        assertEquals(3, registry.findEnabled().size());
        assertEquals(DigitalEmployeeRegistry.DEFAULT_EMPLOYEE_ID, registry.defaultEmployeeId());
        assertTrue(registry.findById("general-assistant").isPresent());
        assertTrue(registry.findById("research-analyst").isPresent());
        assertTrue(registry.findById("ops-oncall").isPresent());

        // Re-initializing over non-empty repository does not overwrite customized rows
        DigitalEmployeeProfile customized = registry.findById("ops-oncall").orElseThrow().toBuilder()
                .name("Ops Guardian")
                .model("gemini-3.5-pro")
                .allowedTools(List.of("shell", "web"))
                .build();
        registry.save(customized);

        PersistentDigitalEmployeeRegistry reloaded = new PersistentDigitalEmployeeRegistry(repo);
        DigitalEmployeeProfile loadedOps = reloaded.findById("ops-oncall").orElseThrow();
        assertEquals("Ops Guardian", loadedOps.name());
        assertEquals("gemini-3.5-pro", loadedOps.model());
        assertEquals(List.of("shell", "web"), loadedOps.allowedTools());
        // Original employeeNo & department are preserved across updates
        assertEquals("EMP-003", repo.findById("ops-oncall").orElseThrow().employeeNo());
        assertEquals("Platform", repo.findById("ops-oncall").orElseThrow().department());

        // Create new employee and disable/delete
        DigitalEmployeeProfile finance = DigitalEmployeeProfile.builder()
                .employeeId("finance-auditor")
                .name("Finance Auditor")
                .role("Compliance Specialist")
                .skills(List.of("audit", "reporting"))
                .enabled(false)
                .build();
        reloaded.save(finance);
        assertEquals(4, reloaded.findAll().size());
        assertEquals(3, reloaded.findEnabled().size());
        assertTrue(reloaded.deleteById("finance-auditor"));
        assertFalse(reloaded.deleteById("finance-auditor"));
        assertEquals(3, reloaded.findAll().size());
    }

    private static final class StubDigitalEmployeeRepository implements DigitalEmployeeRepository {

        private final ConcurrentHashMap<String, DigitalEmployeeRecord> store = new ConcurrentHashMap<>();

        @Override
        public long countAll() {
            return store.size();
        }

        @Override
        public void create(DigitalEmployeeRecord record) {
            store.put(record.employeeId(), record);
        }

        @Override
        public void upsert(DigitalEmployeeRecord record) {
            Instant now = record.updatedAt() != null ? record.updatedAt() : Instant.now();
            DigitalEmployeeRecord normalized = new DigitalEmployeeRecord(
                    record.employeeId(),
                    record.employeeNo(),
                    record.name(),
                    record.role(),
                    record.department(),
                    record.systemPrompt(),
                    record.model(),
                    record.skillsJson(),
                    record.allowedToolsJson(),
                    record.interruptOnJson(),
                    record.workspaceDir(),
                    record.maxSteps(),
                    record.enabled(),
                    record.isDefault(),
                    record.metadataJson(),
                    record.createdAt() != null ? record.createdAt() : now,
                    now);
            store.put(normalized.employeeId(), normalized);
        }

        @Override
        public Optional<DigitalEmployeeRecord> findById(String employeeId) {
            return Optional.ofNullable(store.get(employeeId));
        }

        @Override
        public Optional<DigitalEmployeeRecord> findByEmployeeNo(String employeeNo) {
            return store.values().stream()
                    .filter(r -> employeeNo.equals(r.employeeNo()))
                    .findFirst();
        }

        @Override
        public Optional<DigitalEmployeeRecord> findDefault() {
            return store.values().stream()
                    .filter(r -> r.isDefault() && r.enabled())
                    .min(Comparator.comparing(DigitalEmployeeRecord::employeeId));
        }

        @Override
        public List<DigitalEmployeeRecord> listAll() {
            return store.values().stream()
                    .sorted(Comparator.comparing(DigitalEmployeeRecord::employeeId))
                    .toList();
        }

        @Override
        public List<DigitalEmployeeRecord> listEnabled() {
            return store.values().stream()
                    .filter(DigitalEmployeeRecord::enabled)
                    .sorted(Comparator.comparing(DigitalEmployeeRecord::employeeId))
                    .toList();
        }

        @Override
        public int updateEnabled(String employeeId, boolean enabled) {
            DigitalEmployeeRecord existing = store.get(employeeId);
            if (existing == null) {
                return 0;
            }
            store.put(
                    employeeId,
                    new DigitalEmployeeRecord(
                            existing.employeeId(),
                            existing.employeeNo(),
                            existing.name(),
                            existing.role(),
                            existing.department(),
                            existing.systemPrompt(),
                            existing.model(),
                            existing.skillsJson(),
                            existing.allowedToolsJson(),
                            existing.interruptOnJson(),
                            existing.workspaceDir(),
                            existing.maxSteps(),
                            enabled,
                            existing.isDefault(),
                            existing.metadataJson(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        }

        @Override
        public int deleteById(String employeeId) {
            return store.remove(employeeId) != null ? 1 : 0;
        }
    }
}
