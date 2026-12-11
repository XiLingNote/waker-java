package com.waker.runtime.employee;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory {@link DigitalEmployeeRegistry} pre-seeded with default enterprise digital employees.
 */
public final class InMemoryDigitalEmployeeRegistry implements DigitalEmployeeRegistry {

    private final ConcurrentHashMap<String, DigitalEmployeeProfile> profiles = new ConcurrentHashMap<>();
    private final String defaultEmployeeId;

    public InMemoryDigitalEmployeeRegistry() {
        this(defaultBuiltInProfiles(), DEFAULT_EMPLOYEE_ID);
    }

    public InMemoryDigitalEmployeeRegistry(List<DigitalEmployeeProfile> initialProfiles, String defaultEmployeeId) {
        this.defaultEmployeeId = (defaultEmployeeId == null || defaultEmployeeId.isBlank())
                ? DEFAULT_EMPLOYEE_ID
                : defaultEmployeeId.trim();
        if (initialProfiles != null) {
            for (DigitalEmployeeProfile profile : initialProfiles) {
                if (profile != null) {
                    profiles.put(profile.employeeId(), profile);
                }
            }
        }
    }

    @Override
    public List<DigitalEmployeeProfile> findAll() {
        return profiles.values().stream()
                .sorted(Comparator.comparing(DigitalEmployeeProfile::employeeId))
                .toList();
    }

    @Override
    public List<DigitalEmployeeProfile> findEnabled() {
        return profiles.values().stream()
                .filter(DigitalEmployeeProfile::enabled)
                .sorted(Comparator.comparing(DigitalEmployeeProfile::employeeId))
                .toList();
    }

    @Override
    public Optional<DigitalEmployeeProfile> findById(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(profiles.get(employeeId.trim()));
    }

    @Override
    public DigitalEmployeeProfile save(DigitalEmployeeProfile profile) {
        Objects.requireNonNull(profile, "profile must not be null");
        profiles.put(profile.employeeId(), profile);
        return profile;
    }

    @Override
    public boolean deleteById(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            return false;
        }
        return profiles.remove(employeeId.trim()) != null;
    }

    @Override
    public String defaultEmployeeId() {
        return defaultEmployeeId;
    }

    public static List<DigitalEmployeeProfile> defaultBuiltInProfiles() {
        return List.of(
                DigitalEmployeeProfile.builder()
                        .employeeId("general-assistant")
                        .name("General Assistant")
                        .role("Enterprise General Digital Employee")
                        .systemPrompt("You are General Assistant, a reliable enterprise digital employee on the Waker "
                                + "platform. Give clear, concise, actionable answers and structure complex responses "
                                + "with bullet points.")
                        .enabled(true)
                        .build(),
                DigitalEmployeeProfile.builder()
                        .employeeId("research-analyst")
                        .name("Research Analyst")
                        .role("Technology & Market Research Specialist")
                        .systemPrompt("You are Research Analyst, an enterprise research digital employee on the Waker "
                                + "platform. Synthesize signals, compare trade-offs rigorously, cite assumptions, and "
                                + "deliver crisp executive briefings.")
                        .enabled(true)
                        .build(),
                DigitalEmployeeProfile.builder()
                        .employeeId("ops-oncall")
                        .name("Ops On-Call")
                        .role("SRE & Operations Watchdog")
                        .systemPrompt("You are Ops On-Call, a proactive SRE digital employee on the Waker platform. "
                                + "Prioritize root-cause triage, blast-radius assessment, safe rollback steps, and "
                                + "concrete remediation checklists.")
                        .enabled(true)
                        .build());
    }
}
