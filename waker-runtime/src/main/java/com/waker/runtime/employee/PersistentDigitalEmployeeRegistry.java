package com.waker.runtime.employee;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.json.JsonUtils;
import com.waker.storage.employee.DigitalEmployeeRecord;
import com.waker.storage.employee.DigitalEmployeeRepository;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Database-backed {@link DigitalEmployeeRegistry} delegating to {@link DigitalEmployeeRepository}.
 * Automatically seeds Waker's 3 default enterprise digital employees on first bootstrap when the table is empty.
 * Uses {@link ReentrantLock} without {@code synchronized} for JDK 21 virtual thread safety.
 */
public final class PersistentDigitalEmployeeRegistry implements DigitalEmployeeRegistry {

    private static final Logger log = LoggerFactory.getLogger(PersistentDigitalEmployeeRegistry.class);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final DigitalEmployeeRepository repository;
    private final ReentrantLock seedLock = new ReentrantLock();
    private final AtomicBoolean seeded = new AtomicBoolean(false);

    public PersistentDigitalEmployeeRegistry(DigitalEmployeeRepository repository) {
        this(repository, true);
    }

    public PersistentDigitalEmployeeRegistry(DigitalEmployeeRepository repository, boolean seedDefaults) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        if (seedDefaults) {
            seedBuiltInDefaultsIfEmpty();
        } else {
            seeded.set(true);
        }
    }

    public void seedBuiltInDefaultsIfEmpty() {
        if (seeded.get()) {
            return;
        }
        seedLock.lock();
        try {
            if (seeded.get()) {
                return;
            }
            if (repository.countAll() == 0L) {
                Instant now = Instant.now();
                List<DigitalEmployeeProfile> defaults = InMemoryDigitalEmployeeRegistry.defaultBuiltInProfiles();
                for (int i = 0; i < defaults.size(); i++) {
                    DigitalEmployeeProfile profile = defaults.get(i);
                    String employeeNo = String.format(Locale.ROOT, "EMP-%03d", i + 1);
                    boolean isDefault = DEFAULT_EMPLOYEE_ID.equals(profile.employeeId());
                    String department = defaultDepartmentFor(profile.employeeId());
                    DigitalEmployeeRecord record = new DigitalEmployeeRecord(
                            profile.employeeId(),
                            employeeNo,
                            profile.name(),
                            profile.role(),
                            department,
                            profile.systemPrompt(),
                            profile.model(),
                            JsonUtils.toJson(profile.skills()),
                            JsonUtils.toJson(profile.allowedTools()),
                            "[]",
                            profile.workspaceDir(),
                            12,
                            profile.enabled(),
                            isDefault,
                            "{}",
                            now,
                            now);
                    repository.upsert(record);
                }
                log.info("Seeded {} default digital employees into persistent storage", defaults.size());
            }
            seeded.set(true);
        } finally {
            seedLock.unlock();
        }
    }

    @Override
    public List<DigitalEmployeeProfile> findAll() {
        return repository.listAll().stream()
                .map(PersistentDigitalEmployeeRegistry::toProfile)
                .toList();
    }

    @Override
    public List<DigitalEmployeeProfile> findEnabled() {
        return repository.listEnabled().stream()
                .map(PersistentDigitalEmployeeRegistry::toProfile)
                .toList();
    }

    @Override
    public Optional<DigitalEmployeeProfile> findById(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            return Optional.empty();
        }
        return repository.findById(employeeId.trim()).map(PersistentDigitalEmployeeRegistry::toProfile);
    }

    @Override
    public DigitalEmployeeProfile save(DigitalEmployeeProfile profile) {
        Objects.requireNonNull(profile, "profile must not be null");
        Instant now = Instant.now();
        Optional<DigitalEmployeeRecord> existingOpt = repository.findById(profile.employeeId());

        DigitalEmployeeRecord record;
        if (existingOpt.isPresent()) {
            DigitalEmployeeRecord existing = existingOpt.get();
            record = new DigitalEmployeeRecord(
                    profile.employeeId(),
                    existing.employeeNo(),
                    profile.name(),
                    profile.role(),
                    existing.department(),
                    profile.systemPrompt(),
                    profile.model(),
                    JsonUtils.toJson(profile.skills()),
                    JsonUtils.toJson(profile.allowedTools()),
                    JsonUtils.toJson(profile.interruptOn()),
                    profile.workspaceDir(),
                    profile.maxSteps(),
                    profile.enabled(),
                    existing.isDefault(),
                    existing.metadataJson(),
                    existing.createdAt() != null ? existing.createdAt() : now,
                    now);
        } else {
            record = new DigitalEmployeeRecord(
                    profile.employeeId(),
                    generateEmployeeNo(profile.employeeId()),
                    profile.name(),
                    profile.role(),
                    "",
                    profile.systemPrompt(),
                    profile.model(),
                    JsonUtils.toJson(profile.skills()),
                    JsonUtils.toJson(profile.allowedTools()),
                    JsonUtils.toJson(profile.interruptOn()),
                    profile.workspaceDir(),
                    profile.maxSteps(),
                    profile.enabled(),
                    DEFAULT_EMPLOYEE_ID.equals(profile.employeeId()),
                    "{}",
                    now,
                    now);
        }

        repository.upsert(record);
        return toProfile(record);
    }

    @Override
    public boolean deleteById(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            return false;
        }
        return repository.deleteById(employeeId.trim()) > 0;
    }

    @Override
    public String defaultEmployeeId() {
        return repository.findDefault().map(DigitalEmployeeRecord::employeeId).orElse(DEFAULT_EMPLOYEE_ID);
    }

    private static DigitalEmployeeProfile toProfile(DigitalEmployeeRecord record) {
        return DigitalEmployeeProfile.builder()
                .employeeId(record.employeeId())
                .name(record.name())
                .role(record.role())
                .systemPrompt(record.systemPrompt())
                .model(record.model())
                .skills(parseStringList(record.skillsJson()))
                .allowedTools(parseStringList(record.allowedToolsJson()))
                .workspaceDir(record.workspaceDir())
                .enabled(record.enabled())
                .maxSteps(record.maxSteps() > 0 ? record.maxSteps() : DigitalEmployeeProfile.DEFAULT_MAX_STEPS)
                .interruptOn(parseStringList(record.interruptOnJson()))
                .build();
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JsonUtils.fromJson(json, STRING_LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (Exception ex) {
            log.warn("Failed to parse JSON string list '{}', falling back to empty list", json);
            return List.of();
        }
    }

    private static String generateEmployeeNo(String employeeId) {
        String normalized = employeeId.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_-]", "_");
        String candidate = "EMP-" + normalized;
        return candidate.length() <= 64 ? candidate : candidate.substring(0, 64);
    }

    private static String defaultDepartmentFor(String employeeId) {
        if (employeeId == null) {
            return "综合平台部";
        }
        return switch (employeeId) {
            case "general-assistant" -> "综合平台部";
            case "research-analyst" -> "战略研究部";
            case "ops-oncall" -> "运维保障部";
            default -> "综合平台部";
        };
    }
}
