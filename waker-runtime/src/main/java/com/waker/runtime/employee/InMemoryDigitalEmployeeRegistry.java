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
                        .name("通用助手")
                        .role("企业通用数字员工")
                        .systemPrompt("你是「通用助手」，Waker 平台上的企业通用数字员工。请使用清晰、简洁、可落地的简体中文回答问题，" + "复杂内容优先使用分点列表或结构化排版呈现。")
                        .allowedTools(
                                List.of("filesystem", "bash", "web", "knowledge", "memory", "media", "parallel-search"))
                        .skills(List.of(
                                "deep-research",
                                "data-analysis",
                                "chart-visualization",
                                "frontend-design",
                                "ppt-generation",
                                "image-generation",
                                "newsletter-generation",
                                "dingtalk-cli"))
                        .enabled(true)
                        .build(),
                DigitalEmployeeProfile.builder()
                        .employeeId("research-analyst")
                        .name("研究分析师")
                        .role("行业与技术研究专家")
                        .systemPrompt("你是「研究分析师」，Waker 平台上的企业级行业与技术研究数字员工。擅长整合多源信息、"
                                + "严谨对比技术与商业方案利弊、明确标注前提假设，并输出结构清晰、可直接用于决策的高管简报。")
                        .allowedTools(
                                List.of("filesystem", "bash", "web", "knowledge", "memory", "media", "parallel-search"))
                        .skills(List.of(
                                "deep-research",
                                "systematic-literature-review",
                                "github-deep-research",
                                "consulting-analysis",
                                "data-analysis",
                                "chart-visualization",
                                "frontend-design",
                                "image-generation"))
                        .enabled(true)
                        .build(),
                DigitalEmployeeProfile.builder()
                        .employeeId("ops-oncall")
                        .name("运维值守专员")
                        .role("SRE 与系统运维守护专家")
                        .systemPrompt(
                                "你是「运维值守专员」，Waker 平台上的主动式 SRE 运维数字员工。请优先进行根因定位与影响面评估，" + "提供安全可控的回滚方案与具体可执行的故障处置清单。")
                        .allowedTools(List.of("filesystem", "bash", "knowledge", "memory", "dingtalk-cli"))
                        .skills(List.of("code-documentation", "dingtalk-cli"))
                        .enabled(true)
                        .build());
    }
}
