package com.waker.server.employee;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.agui.DigitalEmployeeAguiRegistrar;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.storage.employee.DigitalEmployeeRecord;
import com.waker.storage.employee.DigitalEmployeeRepository;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Manages the full lifecycle of Waker digital employees across both in-memory and PostgreSQL registries,
 * enforcing ID/workspace validation, default-employee protection, and instant synchronization with
 * {@link DigitalEmployeeAgentFactory} and {@link DigitalEmployeeAguiRegistrar}.
 */
@Service
public final class DigitalEmployeeService {

    private static final Pattern VALID_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$");
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final DigitalEmployeeRegistry employeeRegistry;
    private final DigitalEmployeeAgentFactory agentFactory;
    private final DigitalEmployeeAguiRegistrar aguiRegistrar;
    private final DigitalEmployeeRepository employeeRepository;
    private final ConcurrentHashMap<String, ExtendedMetadata> inMemoryExtras = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> employeeLocks = new ConcurrentHashMap<>();

    public DigitalEmployeeService(
            DigitalEmployeeRegistry employeeRegistry,
            DigitalEmployeeAgentFactory agentFactory,
            DigitalEmployeeAguiRegistrar aguiRegistrar,
            ObjectProvider<DigitalEmployeeRepository> employeeRepositoryProvider) {
        this.employeeRegistry = Objects.requireNonNull(employeeRegistry, "employeeRegistry must not be null");
        this.agentFactory = Objects.requireNonNull(agentFactory, "agentFactory must not be null");
        this.aguiRegistrar = Objects.requireNonNull(aguiRegistrar, "aguiRegistrar must not be null");
        this.employeeRepository =
                employeeRepositoryProvider == null ? null : employeeRepositoryProvider.getIfAvailable();
    }

    public List<EmployeeView> list(Boolean enabledFilter, String statusFilter) {
        Boolean effectiveEnabled = resolveEnabledFilter(enabledFilter, statusFilter);
        List<DigitalEmployeeProfile> profiles =
                Boolean.TRUE.equals(effectiveEnabled) ? employeeRegistry.findEnabled() : employeeRegistry.findAll();
        if (Boolean.FALSE.equals(effectiveEnabled)) {
            profiles = profiles.stream().filter(p -> !p.enabled()).toList();
        }
        return profiles.stream().map(this::toView).toList();
    }

    public EmployeeView get(String employeeId) {
        String id = validateEmployeeId(employeeId);
        DigitalEmployeeProfile profile = employeeRegistry
                .findById(id)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Digital employee not found: " + id));
        return toView(profile);
    }

    public EmployeeView create(CreateCommand cmd) {
        Objects.requireNonNull(cmd, "create command must not be null");
        String id = validateEmployeeId(cmd.employeeId());
        if ("default".equalsIgnoreCase(id)) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Reserved employeeId 'default' cannot be created");
        }
        boolean enabled = resolveEnabledFlag(cmd.enabled(), cmd.status(), true);
        String systemPrompt = resolveSystemPrompt(cmd.systemPrompt(), cmd.bible(), cmd.name(), cmd.role());
        int maxSteps = validateMaxSteps(cmd.maxSteps(), 12);
        List<String> cleanInterruptOn = sanitizeList(cmd.interruptOn());

        DigitalEmployeeProfile profile = buildValidatedProfile(
                id,
                cmd.name(),
                cmd.role(),
                systemPrompt,
                cmd.model(),
                cmd.skills(),
                cmd.allowedTools(),
                cmd.workspaceDir(),
                enabled,
                maxSteps,
                cleanInterruptOn);

        ReentrantLock lock = lockFor(id);
        lock.lock();
        try {
            if (employeeRegistry.findById(id).isPresent()) {
                throw new WakerException(ErrorCode.CONFLICT, "Digital employee already exists: " + id);
            }
            String cleanEmployeeNo = normalizeOptional(cmd.employeeNo());
            if (cleanEmployeeNo != null && employeeRepository != null) {
                Optional<DigitalEmployeeRecord> byNo = employeeRepository.findByEmployeeNo(cleanEmployeeNo);
                if (byNo.isPresent() && !id.equals(byNo.get().employeeId())) {
                    throw new WakerException(ErrorCode.CONFLICT, "Employee number already exists: " + cleanEmployeeNo);
                }
            }
            DigitalEmployeeProfile saved = employeeRegistry.save(profile);
            persistExtendedMetadata(
                    saved,
                    cleanEmployeeNo,
                    normalizeOptional(cmd.department()),
                    cmd.interruptOn(),
                    maxSteps,
                    cmd.metadata());
            syncRuntime(id);
            return toView(saved);
        } finally {
            lock.unlock();
        }
    }

    public EmployeeView update(String employeeId, UpdateCommand cmd) {
        String id = validateEmployeeId(employeeId);
        Objects.requireNonNull(cmd, "update command must not be null");

        ReentrantLock lock = lockFor(id);
        lock.lock();
        try {
            DigitalEmployeeProfile existing = employeeRegistry
                    .findById(id)
                    .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Digital employee not found: " + id));
            ExtendedMetadata existingExtra = readExtendedMetadata(id);

            String nextName = cmd.name() != null ? cmd.name() : existing.name();
            String nextRole = cmd.role() != null ? cmd.role() : existing.role();
            String nextPrompt = existing.systemPrompt();
            if (cmd.systemPrompt() != null) {
                nextPrompt = cmd.systemPrompt();
            } else if (cmd.bible() != null && !cmd.bible().isEmpty()) {
                nextPrompt = renderBiblePrompt(cmd.bible(), nextName, nextRole);
            }
            String nextModel = cmd.model() == null
                    ? existing.model()
                    : (cmd.model().isBlank() ? null : cmd.model().trim());
            List<String> nextSkills = cmd.skills() != null ? cmd.skills() : existing.skills();
            List<String> nextTools = cmd.allowedTools() != null ? cmd.allowedTools() : existing.allowedTools();
            String nextWorkspace = cmd.workspaceDir() != null ? cmd.workspaceDir() : existing.workspaceDir();
            boolean nextEnabled = resolveEnabledFlag(cmd.enabled(), cmd.status(), existing.enabled());
            int nextMaxSteps = cmd.maxSteps() != null
                    ? validateMaxSteps(cmd.maxSteps(), existingExtra.maxSteps())
                    : existingExtra.maxSteps();
            List<String> nextInterruptOn =
                    cmd.interruptOn() != null ? sanitizeList(cmd.interruptOn()) : existingExtra.interruptOn();

            DigitalEmployeeProfile updatedProfile = buildValidatedProfile(
                    id,
                    nextName,
                    nextRole,
                    nextPrompt,
                    nextModel,
                    nextSkills,
                    nextTools,
                    nextWorkspace,
                    nextEnabled,
                    nextMaxSteps,
                    nextInterruptOn);

            String nextEmployeeNo =
                    cmd.employeeNo() != null ? normalizeOptional(cmd.employeeNo()) : existingExtra.employeeNo();
            if (nextEmployeeNo != null && employeeRepository != null) {
                Optional<DigitalEmployeeRecord> byNo = employeeRepository.findByEmployeeNo(nextEmployeeNo);
                if (byNo.isPresent() && !id.equals(byNo.get().employeeId())) {
                    throw new WakerException(ErrorCode.CONFLICT, "Employee number already exists: " + nextEmployeeNo);
                }
            }
            String nextDepartment = cmd.department() != null ? cmd.department().trim() : existingExtra.department();
            Map<String, Object> nextMeta = cmd.metadata() != null ? cmd.metadata() : existingExtra.metadata();

            DigitalEmployeeProfile saved = employeeRegistry.save(updatedProfile);
            persistExtendedMetadata(saved, nextEmployeeNo, nextDepartment, nextInterruptOn, nextMaxSteps, nextMeta);
            syncRuntime(id);
            return toView(saved);
        } finally {
            lock.unlock();
        }
    }

    public EmployeeView setEnabled(String employeeId, boolean enabled) {
        return update(
                employeeId,
                new UpdateCommand(
                        null, null, null, null, null, null, null, null, enabled, null, null, null, null, null, null));
    }

    public EmployeeView updatePolicy(String employeeId, PolicyCommand cmd) {
        Objects.requireNonNull(cmd, "policy command must not be null");
        return update(
                employeeId,
                new UpdateCommand(
                        null,
                        null,
                        null,
                        null,
                        cmd.model(),
                        cmd.skills(),
                        cmd.allowedTools(),
                        null,
                        cmd.enabled(),
                        cmd.status(),
                        null,
                        null,
                        cmd.interruptOn(),
                        cmd.maxSteps(),
                        null));
    }

    public void delete(String employeeId) {
        String id = validateEmployeeId(employeeId);
        if (DigitalEmployeeRegistry.DEFAULT_EMPLOYEE_ID.equals(id)
                || Objects.equals(employeeRegistry.defaultEmployeeId(), id)) {
            throw new WakerException(ErrorCode.CONFLICT, "Cannot delete default digital employee: " + id);
        }

        ReentrantLock lock = lockFor(id);
        lock.lock();
        try {
            boolean deleted = employeeRegistry.deleteById(id);
            if (!deleted) {
                throw new WakerException(ErrorCode.NOT_FOUND, "Digital employee not found: " + id);
            }
            inMemoryExtras.remove(id);
            syncRuntime(id);
        } finally {
            lock.unlock();
        }
    }

    private void syncRuntime(String employeeId) {
        agentFactory.evictAgent(employeeId);
        aguiRegistrar.sync();
    }

    private DigitalEmployeeProfile buildValidatedProfile(
            String id,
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
        String cleanWorkspace = validateWorkspaceInput(workspaceDir);
        DigitalEmployeeProfile profile;
        try {
            profile = DigitalEmployeeProfile.builder()
                    .employeeId(id)
                    .name(name)
                    .role(role)
                    .systemPrompt(systemPrompt)
                    .model(model)
                    .skills(skills)
                    .allowedTools(allowedTools)
                    .workspaceDir(cleanWorkspace)
                    .enabled(enabled)
                    .maxSteps(maxSteps)
                    .interruptOn(interruptOn)
                    .build();
        } catch (WakerException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, ex.getMessage(), ex);
        }
        try {
            agentFactory.resolveWorkspace(profile);
        } catch (WakerException ex) {
            ErrorCode mapped = (ErrorCode.PATH_TRAVERSAL_DENIED
                                    .code()
                                    .equals(ex.errorCode().code())
                            || "WORKSPACE_PATH_TRAVERSAL".equals(ex.code()))
                    ? ErrorCode.PATH_TRAVERSAL_DENIED
                    : ErrorCode.INVALID_ARGUMENT;
            throw new WakerException(mapped, ex.getMessage(), ex);
        }
        return profile;
    }

    private static String validateEmployeeId(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "employeeId must not be blank");
        }
        String trimmed = employeeId.trim();
        if (!VALID_ID_PATTERN.matcher(trimmed).matches()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "employeeId must match " + VALID_ID_PATTERN.pattern() + ", got: " + employeeId);
        }
        return trimmed;
    }

    private static String validateWorkspaceInput(String workspaceDir) {
        if (workspaceDir == null || workspaceDir.isBlank()) {
            return null;
        }
        String trimmed = workspaceDir.trim();
        if (trimmed.indexOf('\0') >= 0) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid workspace_dir containing NUL byte");
        }
        String normalizedSep = trimmed.replace('\\', '/');
        for (String seg : normalizedSep.split("/")) {
            if ("..".equals(seg)) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED, "workspace_dir must not contain '..': " + workspaceDir);
            }
        }
        Path p = Path.of(trimmed);
        if (p.isAbsolute()) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    "workspace_dir must be a relative path within workspaceRoot: " + workspaceDir);
        }
        return trimmed;
    }

    private static int validateMaxSteps(Integer requested, int fallback) {
        if (requested == null) {
            return fallback;
        }
        if (requested < 1 || requested > 100) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "max_steps must be between 1 and 100");
        }
        return requested;
    }

    private static Boolean resolveEnabledFilter(Boolean enabled, String status) {
        if (status != null && !status.isBlank()) {
            String s = status.trim().toLowerCase(Locale.ROOT);
            boolean fromStatus =
                    switch (s) {
                        case "active", "enabled" -> true;
                        case "disabled", "inactive" -> false;
                        default -> throw new WakerException(
                                ErrorCode.INVALID_ARGUMENT, "Unsupported status filter: " + status);
                    };
            if (enabled != null && enabled != fromStatus) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Conflicting enabled and status filters");
            }
            return fromStatus;
        }
        return enabled;
    }

    private static boolean resolveEnabledFlag(Boolean enabled, String status, boolean defaultValue) {
        if (enabled != null) {
            return enabled;
        }
        if (status != null && !status.isBlank()) {
            String s = status.trim().toLowerCase(Locale.ROOT);
            return switch (s) {
                case "active", "enabled" -> true;
                case "disabled", "inactive" -> false;
                default -> throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unsupported status value: " + status);
            };
        }
        return defaultValue;
    }

    private static String resolveSystemPrompt(
            String systemPrompt, Map<String, Object> bible, String name, String role) {
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            return systemPrompt.trim();
        }
        if (bible != null && !bible.isEmpty()) {
            return renderBiblePrompt(bible, name, role);
        }
        return "";
    }

    private static String renderBiblePrompt(Map<String, Object> bible, String name, String role) {
        StringBuilder sb = new StringBuilder();
        if (name != null && !name.isBlank()) {
            sb.append("You are ").append(name.trim());
            if (role != null && !role.isBlank()) {
                sb.append(" (").append(role.trim()).append(')');
            }
            sb.append(".\n");
        }
        Object identity = bible.get("identity");
        if (identity != null && !String.valueOf(identity).isBlank()) {
            sb.append("Identity: ").append(String.valueOf(identity).trim()).append('\n');
        }
        Object responsibilities = bible.get("responsibilities");
        if (responsibilities instanceof List<?> list && !list.isEmpty()) {
            sb.append("Responsibilities:\n");
            list.forEach(item -> sb.append("- ").append(item).append('\n'));
        }
        Object constraints = bible.get("constraints");
        if (constraints instanceof List<?> list && !list.isEmpty()) {
            sb.append("Constraints:\n");
            list.forEach(item -> sb.append("- ").append(item).append('\n'));
        }
        Object style = bible.get("style");
        if (style != null && !String.valueOf(style).isBlank()) {
            sb.append("Style: ").append(String.valueOf(style).trim()).append('\n');
        }
        return sb.toString().trim();
    }

    private void persistExtendedMetadata(
            DigitalEmployeeProfile saved,
            String employeeNo,
            String department,
            List<String> interruptOn,
            int maxSteps,
            Map<String, Object> metadata) {
        List<String> cleanInterruptOn = sanitizeList(interruptOn);
        Map<String, Object> cleanMeta = metadata == null ? Map.of() : Map.copyOf(metadata);
        String cleanDept = department == null ? "" : department;
        String effectiveEmpNo = employeeNo;

        if (employeeRepository != null) {
            Optional<DigitalEmployeeRecord> dbOpt = employeeRepository.findById(saved.employeeId());
            if (dbOpt.isPresent()) {
                DigitalEmployeeRecord existing = dbOpt.get();
                effectiveEmpNo = effectiveEmpNo != null ? effectiveEmpNo : existing.employeeNo();
                DigitalEmployeeRecord merged = new DigitalEmployeeRecord(
                        saved.employeeId(),
                        effectiveEmpNo,
                        saved.name(),
                        saved.role(),
                        cleanDept,
                        saved.systemPrompt(),
                        saved.model(),
                        JsonUtils.toJson(saved.skills()),
                        JsonUtils.toJson(saved.allowedTools()),
                        JsonUtils.toJson(cleanInterruptOn),
                        saved.workspaceDir(),
                        maxSteps,
                        saved.enabled(),
                        existing.isDefault(),
                        JsonUtils.toJson(cleanMeta),
                        existing.createdAt() != null ? existing.createdAt() : Instant.now(),
                        Instant.now());
                employeeRepository.upsert(merged);
            }
        }
        inMemoryExtras.put(
                saved.employeeId(),
                new ExtendedMetadata(effectiveEmpNo, cleanDept, cleanInterruptOn, maxSteps, cleanMeta));
    }

    private ExtendedMetadata readExtendedMetadata(String employeeId) {
        if (employeeRepository != null) {
            Optional<DigitalEmployeeRecord> dbOpt = employeeRepository.findById(employeeId);
            if (dbOpt.isPresent()) {
                DigitalEmployeeRecord r = dbOpt.get();
                return new ExtendedMetadata(
                        r.employeeNo(),
                        r.department() == null ? "" : r.department(),
                        parseStringList(r.interruptOnJson()),
                        r.maxSteps() > 0 ? r.maxSteps() : 12,
                        parseMap(r.metadataJson()));
            }
        }
        return inMemoryExtras.getOrDefault(employeeId, new ExtendedMetadata(null, "", List.of(), 12, Map.of()));
    }

    private EmployeeView toView(DigitalEmployeeProfile profile) {
        ExtendedMetadata extra = readExtendedMetadata(profile.employeeId());
        boolean isDefault = DigitalEmployeeRegistry.DEFAULT_EMPLOYEE_ID.equals(profile.employeeId())
                || Objects.equals(employeeRegistry.defaultEmployeeId(), profile.employeeId());
        return new EmployeeView(
                profile,
                extra.employeeNo(),
                extra.department(),
                extra.interruptOn(),
                extra.maxSteps(),
                extra.metadata(),
                isDefault);
    }

    private ReentrantLock lockFor(String employeeId) {
        return employeeLocks.computeIfAbsent(employeeId, ignored -> new ReentrantLock());
    }

    private static String normalizeOptional(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static List<String> sanitizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                set.add(v.trim());
            }
        }
        return List.copyOf(new ArrayList<>(set));
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JsonUtils.fromJson(json, STRING_LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private record ExtendedMetadata(
            String employeeNo,
            String department,
            List<String> interruptOn,
            int maxSteps,
            Map<String, Object> metadata) {}

    public record CreateCommand(
            String employeeId,
            String name,
            String role,
            String systemPrompt,
            String model,
            List<String> skills,
            List<String> allowedTools,
            String workspaceDir,
            Boolean enabled,
            String status,
            String employeeNo,
            String department,
            List<String> interruptOn,
            Integer maxSteps,
            Map<String, Object> bible,
            Map<String, Object> metadata) {}

    public record UpdateCommand(
            String name,
            String role,
            String systemPrompt,
            Map<String, Object> bible,
            String model,
            List<String> skills,
            List<String> allowedTools,
            String workspaceDir,
            Boolean enabled,
            String status,
            String employeeNo,
            String department,
            List<String> interruptOn,
            Integer maxSteps,
            Map<String, Object> metadata) {}

    public record PolicyCommand(
            List<String> skills,
            List<String> allowedTools,
            List<String> interruptOn,
            String model,
            Boolean enabled,
            String status,
            Integer maxSteps) {}

    public record EmployeeView(
            DigitalEmployeeProfile profile,
            String employeeNo,
            String department,
            List<String> interruptOn,
            int maxSteps,
            Map<String, Object> metadata,
            boolean isDefault) {}
}
