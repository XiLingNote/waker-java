package com.waker.knowledge.memory;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.trace.TraceContext;
import com.waker.knowledge.support.TextSearchTokenizer;
import com.waker.storage.memory.MemoryRecord;
import com.waker.storage.memory.MemoryRepository;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.lang.Nullable;

/**
 * DeerMem long-term memory service supporting:
 * <ul>
 *     <li>Global/agent-scoped isolation ({@code userId + agentName})</li>
 *     <li>Project-scoped isolation ({@code userId + projectId}) with {@code memoryEnabled} enforcement</li>
 *     <li>In-memory fallback when PostgreSQL {@link MemoryRepository} is unavailable</li>
 *     <li>Memory correction boosting, access renewal ({@code touchAccessed}), and half-life decay eviction</li>
 *     <li>Verified / frequently-accessed global memory promotion to {@code ProjectMemory}</li>
 *     <li>Virtual-thread async extraction with {@link TraceContext} propagation</li>
 * </ul>
 */
public final class DeerMemService implements AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DeerMemService.class);

    public static final int DEFAULT_MAX_FACTS_PER_SCOPE = 50;
    public static final double DEFAULT_HALF_LIFE_DAYS = 30.0;
    public static final int DEFAULT_PROMOTION_MIN_ACCESS_COUNT = 2;
    public static final double DEFAULT_PROMOTION_MIN_CONFIDENCE = 0.80;
    public static final double DEFAULT_CORRECTION_BOOST_DELTA = 0.35;
    public static final int MAX_IMPORT_ITEMS = 500;
    public static final int MAX_FACT_TEXT_LENGTH = 2000;
    public static final int MAX_AGENT_NAME_LENGTH = 128;
    public static final int MAX_METADATA_JSON_LENGTH = 4096;

    private final MemoryRepository memoryRepository;

    @Nullable
    private final ProjectRepository projectRepository;

    private final MemoryExtractor memoryExtractor;
    private final int maxFactsPerScope;
    private final double defaultHalfLifeDays;
    private final int promotionMinAccessCount;
    private final double promotionMinConfidence;
    private final double correctionBoostDelta;
    private final Clock clock;

    private final ConcurrentHashMap<String, ReentrantLock> scopeLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> userBulkLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> accessCounts = new ConcurrentHashMap<>();
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public DeerMemService(@Nullable MemoryRepository memoryRepository, @Nullable MemoryExtractor memoryExtractor) {
        this(
                memoryRepository,
                null,
                memoryExtractor,
                DEFAULT_MAX_FACTS_PER_SCOPE,
                DEFAULT_HALF_LIFE_DAYS,
                DEFAULT_PROMOTION_MIN_ACCESS_COUNT,
                DEFAULT_PROMOTION_MIN_CONFIDENCE,
                DEFAULT_CORRECTION_BOOST_DELTA,
                Clock.systemUTC());
    }

    public DeerMemService(
            @Nullable MemoryRepository memoryRepository,
            @Nullable ProjectRepository projectRepository,
            @Nullable MemoryExtractor memoryExtractor,
            int maxFactsPerScope,
            double defaultHalfLifeDays) {
        this(
                memoryRepository,
                projectRepository,
                memoryExtractor,
                maxFactsPerScope,
                defaultHalfLifeDays,
                DEFAULT_PROMOTION_MIN_ACCESS_COUNT,
                DEFAULT_PROMOTION_MIN_CONFIDENCE,
                DEFAULT_CORRECTION_BOOST_DELTA,
                Clock.systemUTC());
    }

    public DeerMemService(
            @Nullable MemoryRepository memoryRepository,
            @Nullable ProjectRepository projectRepository,
            @Nullable MemoryExtractor memoryExtractor,
            int maxFactsPerScope,
            double defaultHalfLifeDays,
            int promotionMinAccessCount,
            double promotionMinConfidence,
            double correctionBoostDelta,
            @Nullable Clock clock) {
        this.memoryRepository = memoryRepository != null ? memoryRepository : new InMemoryMemoryRepository();
        this.projectRepository = projectRepository;
        this.memoryExtractor = memoryExtractor != null ? memoryExtractor : new MemoryExtractor();
        this.maxFactsPerScope = maxFactsPerScope > 0 ? maxFactsPerScope : DEFAULT_MAX_FACTS_PER_SCOPE;
        this.defaultHalfLifeDays = defaultHalfLifeDays > 0.0 ? defaultHalfLifeDays : DEFAULT_HALF_LIFE_DAYS;
        this.promotionMinAccessCount =
                promotionMinAccessCount > 0 ? promotionMinAccessCount : DEFAULT_PROMOTION_MIN_ACCESS_COUNT;
        this.promotionMinConfidence = clamp(promotionMinConfidence, 0.1, 1.0);
        this.correctionBoostDelta = correctionBoostDelta > 0.0 ? correctionBoostDelta : DEFAULT_CORRECTION_BOOST_DELTA;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public List<MemoryRecord> listGlobalMemories(String userId, String agentName) {
        requireNonBlank(userId, "userId");
        Instant now = clock.instant();
        return sortByScoreDesc(memoryRepository.listGlobal(userId.trim(), normalizeAgent(agentName)), now);
    }

    public List<MemoryRecord> listProjectMemories(String userId, String projectId) {
        requireNonBlank(userId, "userId");
        requireNonBlank(projectId, "projectId");
        ProjectRecord project = validateProjectOwnership(userId.trim(), projectId.trim());
        if (project != null && !project.memoryEnabled()) {
            return List.of();
        }
        Instant now = clock.instant();
        return sortByScoreDesc(memoryRepository.listByProject(userId.trim(), projectId.trim()), now);
    }

    public MemoryRecord addGlobalMemory(
            String userId, String agentName, String factText, double confidence, double correctionBoost) {
        return addGlobalMemory(userId, agentName, factText, confidence, correctionBoost, defaultHalfLifeDays, Map.of());
    }

    public MemoryRecord addGlobalMemory(
            String userId,
            String agentName,
            String factText,
            double confidence,
            double correctionBoost,
            double halfLifeDays,
            @Nullable Map<String, Object> metadata) {
        return saveMemory(
                userId,
                normalizeAgent(agentName),
                null,
                "global",
                factText,
                confidence,
                correctionBoost,
                halfLifeDays,
                metadata);
    }

    public MemoryRecord addProjectMemory(
            String userId, String projectId, String factText, double confidence, double correctionBoost) {
        return addProjectMemory(
                userId, projectId, factText, confidence, correctionBoost, defaultHalfLifeDays, Map.of());
    }

    public MemoryRecord addProjectMemory(
            String userId,
            String projectId,
            String factText,
            double confidence,
            double correctionBoost,
            double halfLifeDays,
            @Nullable Map<String, Object> metadata) {
        requireNonBlank(userId, "userId");
        requireNonBlank(projectId, "projectId");
        requireProjectMemoryEnabled(userId.trim(), projectId.trim());
        return saveMemory(
                userId.trim(),
                "default",
                projectId.trim(),
                "project",
                factText,
                confidence,
                correctionBoost,
                halfLifeDays,
                metadata);
    }

    /**
     * Corrects an existing memory fact, boosting its correction priority and renewing its access timestamp.
     */
    public MemoryRecord correctMemory(
            String userId, String memoryId, String correctedFactText, @Nullable Double boostDelta) {
        requireNonBlank(userId, "userId");
        requireNonBlank(memoryId, "memoryId");
        requireNonBlank(correctedFactText, "correctedFactText");
        String cleanFact = correctedFactText.trim();
        if (MemoryMessageFilter.containsSensitiveSecret(cleanFact)) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Memory fact must not contain sensitive secrets or credentials");
        }
        MemoryRecord existing = requireOwnedMemory(userId.trim(), memoryId.trim());
        double delta = (boostDelta != null && boostDelta > 0.0) ? boostDelta : correctionBoostDelta;
        double nextBoost = Math.max(0.0, existing.correctionBoost()) + delta;
        double nextConfidence = Math.min(1.0, Math.max(existing.confidence(), 0.85));

        memoryRepository.updateFact(existing.id(), userId.trim(), cleanFact, nextConfidence, nextBoost);
        Instant now = clock.instant();
        memoryRepository.touchAccessed(existing.id(), now);
        accessCounts.merge(existing.id(), 1, Integer::sum);
        return requireOwnedMemory(userId.trim(), existing.id());
    }

    public MemoryRecord updateMemory(
            String userId,
            String memoryId,
            @Nullable String factText,
            @Nullable Double confidence,
            @Nullable Double correctionBoost) {
        requireNonBlank(userId, "userId");
        requireNonBlank(memoryId, "memoryId");
        MemoryRecord existing = requireOwnedMemory(userId.trim(), memoryId.trim());
        String nextText = (factText == null || factText.isBlank()) ? existing.factText() : factText.trim();
        if (MemoryMessageFilter.containsSensitiveSecret(nextText)) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Memory fact must not contain sensitive secrets or credentials");
        }
        double nextConf = confidence == null ? existing.confidence() : clamp(confidence, 0.1, 1.0);
        double nextBoost = correctionBoost == null ? existing.correctionBoost() : Math.max(0.0, correctionBoost);
        memoryRepository.updateFact(existing.id(), userId.trim(), nextText, nextConf, nextBoost);
        memoryRepository.touchAccessed(existing.id(), clock.instant());
        return requireOwnedMemory(userId.trim(), existing.id());
    }

    /**
     * Renews {@code lastAccessedAt} for the specified owned memory and records access frequency.
     */
    public MemoryRecord touchAccessed(String userId, String memoryId) {
        requireNonBlank(userId, "userId");
        requireNonBlank(memoryId, "memoryId");
        MemoryRecord existing = requireOwnedMemory(userId.trim(), memoryId.trim());
        Instant now = clock.instant();
        memoryRepository.touchAccessed(existing.id(), now);
        accessCounts.merge(existing.id(), 1, Integer::sum);
        return requireOwnedMemory(userId.trim(), existing.id());
    }

    public void deleteMemory(String userId, String memoryId) {
        requireNonBlank(userId, "userId");
        requireNonBlank(memoryId, "memoryId");
        requireOwnedMemory(userId.trim(), memoryId.trim());
        memoryRepository.deleteById(memoryId.trim(), userId.trim());
        accessCounts.remove(memoryId.trim());
    }

    /**
     * Exports global memories for the specified user (across all agents by default, or filtered by {@code agentName}).
     */
    public List<MemoryRecord> exportGlobalMemories(String userId, @Nullable String agentName) {
        requireNonBlank(userId, "userId");
        String uid = userId.trim();
        Instant now = clock.instant();
        if (agentName == null || agentName.isBlank() || "all".equalsIgnoreCase(agentName.trim())) {
            return sortByScoreDesc(memoryRepository.listByUserAndScope(uid, "global"), now);
        }
        return sortByScoreDesc(memoryRepository.listGlobal(uid, normalizeAgent(agentName)), now);
    }

    /**
     * Clears global memories for the specified user (across all agents when {@code agentName} is blank or {@code all}).
     */
    public int clearGlobalMemories(String userId, @Nullable String agentName) {
        requireNonBlank(userId, "userId");
        String uid = userId.trim();
        ReentrantLock userLock = userBulkLocks.computeIfAbsent(uid, ignored -> new ReentrantLock());
        userLock.lock();
        try {
            return clearGlobalMemoriesLocked(uid, agentName);
        } finally {
            userLock.unlock();
        }
    }

    /**
     * Validates and imports global memories from a JSON backup in either {@code replace} or {@code merge} mode.
     * All items are strictly validated before any destructive {@code replace} clear executes.
     */
    public ImportMemoryResult importGlobalMemories(
            String userId,
            @Nullable String mode,
            @Nullable String defaultAgentName,
            @Nullable List<ImportMemoryItem> items) {
        requireNonBlank(userId, "userId");
        String uid = userId.trim();

        String normalizedMode =
                (mode == null || mode.isBlank()) ? "merge" : mode.trim().toLowerCase(Locale.ROOT);
        if (!"replace".equals(normalizedMode) && !"merge".equals(normalizedMode)) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Unsupported import mode '" + mode + "' (allowed: replace, merge)");
        }
        if (items == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Import items list is required");
        }
        if (items.size() > MAX_IMPORT_ITEMS) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Too many memory items to import: " + items.size() + " (max " + MAX_IMPORT_ITEMS + ")");
        }

        String fallbackAgent = validateImportAgentName(
                (defaultAgentName == null
                                || defaultAgentName.isBlank()
                                || "all".equalsIgnoreCase(defaultAgentName.trim()))
                        ? "default"
                        : defaultAgentName);

        List<ValidatedImportItem> validated = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            ImportMemoryItem raw = items.get(i);
            if (raw == null) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Memory item at index " + i + " must not be null");
            }
            if (raw.factText() == null || raw.factText().isBlank()) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Memory item at index " + i + " has blank fact_text");
            }
            String cleanFact = raw.factText().trim();
            if (cleanFact.length() > MAX_FACT_TEXT_LENGTH) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT,
                        "Memory item at index "
                                + i
                                + " exceeds maximum fact_text length of "
                                + MAX_FACT_TEXT_LENGTH
                                + " characters");
            }
            if (MemoryMessageFilter.containsSensitiveSecret(cleanFact)) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT,
                        "Memory item at index " + i + " must not contain sensitive secrets or credentials");
            }

            String targetAgent = (raw.agentName() == null || raw.agentName().isBlank())
                    ? fallbackAgent
                    : validateImportAgentName(raw.agentName());

            double confidence = 0.85;
            if (raw.confidence() != null) {
                double c = raw.confidence();
                if (!Double.isFinite(c) || c < 0.0 || c > 1.0) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT,
                            "Memory item at index " + i + " has invalid confidence (must be within [0.0, 1.0])");
                }
                confidence = Math.max(0.1, c);
            }

            double boost = 0.0;
            if (raw.correctionBoost() != null) {
                double b = raw.correctionBoost();
                if (!Double.isFinite(b) || b < 0.0 || b > 5.0) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT,
                            "Memory item at index " + i + " has invalid correction_boost (must be within [0.0, 5.0])");
                }
                boost = b;
            }

            double halfLife = defaultHalfLifeDays;
            if (raw.halfLifeDays() != null) {
                double h = raw.halfLifeDays();
                if (!Double.isFinite(h) || h < 1.0 || h > 3650.0) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT,
                            "Memory item at index " + i + " has invalid half_life_days (must be within [1.0, 3650.0])");
                }
                halfLife = h;
            }

            Map<String, Object> safeMeta = raw.metadata() == null ? Map.of() : new LinkedHashMap<>(raw.metadata());
            if (!safeMeta.isEmpty()) {
                String metaJson = JsonUtils.toJson(safeMeta);
                if (metaJson.length() > MAX_METADATA_JSON_LENGTH) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT,
                            "Memory item at index "
                                    + i
                                    + " metadata exceeds maximum length of "
                                    + MAX_METADATA_JSON_LENGTH
                                    + " characters");
                }
            }

            validated.add(new ValidatedImportItem(targetAgent, cleanFact, confidence, boost, halfLife, safeMeta));
        }

        ReentrantLock userLock = userBulkLocks.computeIfAbsent(uid, ignored -> new ReentrantLock());
        userLock.lock();
        try {
            int deletedCount = 0;
            if ("replace".equals(normalizedMode)) {
                deletedCount = clearGlobalMemoriesLocked(uid, null);
            }
            List<MemoryRecord> imported = new ArrayList<>(validated.size());
            for (ValidatedImportItem item : validated) {
                MemoryRecord saved = saveMemory(
                        uid,
                        item.agentName(),
                        null,
                        "global",
                        item.factText(),
                        item.confidence(),
                        item.correctionBoost(),
                        item.halfLifeDays(),
                        item.metadata());
                imported.add(saved);
            }
            int totalCount = memoryRepository.listByUserAndScope(uid, "global").size();
            return new ImportMemoryResult(
                    normalizedMode, deletedCount, imported.size(), totalCount, List.copyOf(imported));
        } finally {
            userLock.unlock();
        }
    }

    private int clearGlobalMemoriesLocked(String uid, @Nullable String agentName) {
        List<MemoryRecord> targets =
                (agentName == null || agentName.isBlank() || "all".equalsIgnoreCase(agentName.trim()))
                        ? memoryRepository.listByUserAndScope(uid, "global")
                        : memoryRepository.listGlobal(uid, normalizeAgent(agentName));
        if (targets.isEmpty()) {
            return 0;
        }
        List<String> ids = targets.stream().map(MemoryRecord::id).toList();
        int deleted = memoryRepository.deleteByIds(ids);
        for (String id : ids) {
            accessCounts.remove(id);
        }
        return deleted;
    }

    private static String validateImportAgentName(String rawAgent) {
        String trimmed = rawAgent == null ? "" : rawAgent.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return "default";
        }
        if (trimmed.length() > MAX_AGENT_NAME_LENGTH) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "agent_name exceeds maximum length of " + MAX_AGENT_NAME_LENGTH + " characters");
        }
        if (!trimmed.matches("^[a-z0-9._-]+$")) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Invalid agent_name '" + rawAgent + "' (allowed characters: a-z, 0-9, ., _, -)");
        }
        return trimmed;
    }

    public List<MemoryRecord> searchGlobalMemories(
            String userId, String agentName, @Nullable String query, int topK, boolean renewAccess) {
        List<MemoryRecord> candidates = listGlobalMemories(userId, agentName);
        return filterRankAndTouch(candidates, query, topK, renewAccess);
    }

    public List<MemoryRecord> searchProjectMemories(
            String userId, String projectId, @Nullable String query, int topK, boolean renewAccess) {
        List<MemoryRecord> candidates = listProjectMemories(userId, projectId);
        return filterRankAndTouch(candidates, query, topK, renewAccess);
    }

    public List<MemoryRecord> searchMemories(
            String userId,
            @Nullable String agentName,
            @Nullable String projectId,
            @Nullable String query,
            int topK,
            boolean renewAccess) {
        List<MemoryRecord> combined = new ArrayList<>();
        if (projectId != null && !projectId.isBlank()) {
            combined.addAll(listProjectMemories(userId, projectId));
        }
        combined.addAll(listGlobalMemories(userId, agentName));
        return filterRankAndTouch(combined, query, topK, renewAccess);
    }

    /**
     * Promotes a verified or frequently-accessed global memory fact into the target project's {@code ProjectMemory},
     * enforcing ownership and {@code memoryEnabled} checks.
     */
    public MemoryRecord promoteToProjectMemory(String userId, String memoryId, String targetProjectId) {
        return promoteToProjectMemory(userId, memoryId, targetProjectId, false);
    }

    public MemoryRecord promoteToProjectMemory(String userId, String memoryId, String targetProjectId, boolean force) {
        requireNonBlank(userId, "userId");
        requireNonBlank(memoryId, "memoryId");
        requireNonBlank(targetProjectId, "targetProjectId");
        String uid = userId.trim();
        String pid = targetProjectId.trim();

        MemoryRecord source = requireOwnedMemory(uid, memoryId.trim());
        if (!"global".equals(source.scope())) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Only global memories can be promoted to ProjectMemory");
        }

        requireProjectMemoryEnabled(uid, pid);

        if (!force && !isEligibleForProjectPromotion(source)) {
            throw new WakerException(
                    ErrorCode.CONFLICT,
                    "Global memory is not yet verified or frequently accessed enough for project promotion: "
                            + memoryId);
        }

        double promotedConfidence = Math.min(1.0, Math.max(source.confidence(), 0.85));
        double promotedBoost = Math.max(source.correctionBoost(), 0.15);
        double promotedHalfLife = Math.max(source.halfLifeDays(), defaultHalfLifeDays);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("promoted_from_memory_id", source.id());
        metadata.put("promoted_from_scope", "global");
        metadata.put("verified", true);
        metadata.put("promoted_at", clock.instant().toString());

        return saveMemory(
                uid,
                normalizeAgent(source.agentName()),
                pid,
                "project",
                source.factText(),
                promotedConfidence,
                promotedBoost,
                promotedHalfLife,
                metadata);
    }

    /**
     * Promotes a high-value project memory fact into global/agent memory scope.
     */
    public MemoryRecord promoteToGlobal(String userId, String projectId, String memoryId, String targetAgentName) {
        requireNonBlank(userId, "userId");
        requireNonBlank(projectId, "projectId");
        requireNonBlank(memoryId, "memoryId");
        MemoryRecord projectMem = requireOwnedMemory(userId.trim(), memoryId.trim());
        if (!"project".equals(projectMem.scope()) || !Objects.equals(projectId.trim(), projectMem.projectId())) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Project memory not found: " + memoryId);
        }
        double boostedConfidence = Math.min(1.0, Math.max(projectMem.confidence(), 0.9));
        double boostedCorrection = Math.max(projectMem.correctionBoost(), 0.2);
        return addGlobalMemory(
                userId.trim(),
                normalizeAgent(targetAgentName),
                projectMem.factText(),
                boostedConfidence,
                boostedCorrection,
                Math.max(projectMem.halfLifeDays(), defaultHalfLifeDays),
                Map.of("promoted_from_project_id", projectId.trim(), "promoted_from_memory_id", projectMem.id()));
    }

    public CompletableFuture<List<MemoryRecord>> extractAsync(
            String userId,
            String agentName,
            @Nullable String projectId,
            List<MemoryMessageFilter.MemoryMessage> messages) {
        requireNonBlank(userId, "userId");
        TraceContext trace = TraceContext.current().withUserId(userId.trim());
        List<MemoryMessageFilter.MemoryMessage> snapshot = messages == null ? List.of() : List.copyOf(messages);
        return CompletableFuture.supplyAsync(
                () -> {
                    try (TraceContext.Scope ignored = trace.openScope()) {
                        return extractAndPersist(userId, agentName, projectId, snapshot);
                    }
                },
                virtualExecutor);
    }

    public List<MemoryRecord> extractAndPersist(
            String userId,
            String agentName,
            @Nullable String projectId,
            List<MemoryMessageFilter.MemoryMessage> messages) {
        requireNonBlank(userId, "userId");
        String uid = userId.trim();
        boolean isProject = projectId != null && !projectId.isBlank();
        String pid = isProject ? projectId.trim() : null;
        if (isProject) {
            requireProjectMemoryEnabled(uid, pid);
        }

        List<MemoryExtractor.ExtractedFact> extracted = memoryExtractor.extract(messages);
        if (extracted.isEmpty()) {
            return List.of();
        }
        List<MemoryRecord> saved = new ArrayList<>();
        String scope = isProject ? "project" : "global";
        for (MemoryExtractor.ExtractedFact fact : extracted) {
            Map<String, Object> metadata = Map.of(
                    "category",
                    fact.category().name(),
                    "verified",
                    fact.correctionBoost() > 0.0 || fact.confidence() >= promotionMinConfidence);
            MemoryRecord rec = saveMemory(
                    uid,
                    normalizeAgent(agentName),
                    pid,
                    scope,
                    fact.fact(),
                    fact.confidence(),
                    fact.correctionBoost(),
                    fact.halfLifeDays(),
                    metadata);
            saved.add(rec);
        }
        return List.copyOf(saved);
    }

    public String renderMarkdownBlock(String userId, String agentName, @Nullable String projectId, int maxItems) {
        requireNonBlank(userId, "userId");
        int limit = Math.max(1, maxItems);
        Instant now = clock.instant();
        List<MemoryRecord> global = listGlobalMemories(userId, agentName);
        List<MemoryRecord> project =
                (projectId == null || projectId.isBlank()) ? List.of() : listProjectMemories(userId, projectId);

        if (global.isEmpty() && project.isEmpty()) {
            return "";
        }

        StringBuilder md = new StringBuilder("## Long-Term Memory\n");
        if (!global.isEmpty()) {
            md.append("### Global Preferences & Facts\n");
            int count = 0;
            for (MemoryRecord rec : global) {
                if (count++ >= limit) {
                    break;
                }
                md.append("- ").append(rec.factText()).append('\n');
                memoryRepository.touchAccessed(rec.id(), now);
                accessCounts.merge(rec.id(), 1, Integer::sum);
            }
        }
        if (!project.isEmpty()) {
            md.append("### Project Memory\n");
            int count = 0;
            for (MemoryRecord rec : project) {
                if (count++ >= limit) {
                    break;
                }
                md.append("- ").append(rec.factText()).append('\n');
                memoryRepository.touchAccessed(rec.id(), now);
                accessCounts.merge(rec.id(), 1, Integer::sum);
            }
        }
        return md.toString().trim();
    }

    public int evictOverCapacity(
            String userId, String agentName, @Nullable String projectId, String scope, Instant now) {
        String lockKey = buildScopeLockKey(userId, agentName, projectId, scope);
        ReentrantLock lock = scopeLocks.computeIfAbsent(lockKey, k -> new ReentrantLock());
        lock.lock();
        try {
            return evictOverCapacityLocked(userId, agentName, projectId, scope, now);
        } finally {
            lock.unlock();
        }
    }

    public boolean isEligibleForProjectPromotion(MemoryRecord record) {
        if (record == null) {
            return false;
        }
        if (record.correctionBoost() > 0.0) {
            return true;
        }
        if (record.confidence() >= promotionMinConfidence) {
            return true;
        }
        if (accessCounts.getOrDefault(record.id(), 1) >= promotionMinAccessCount) {
            return true;
        }
        if (record.lastAccessedAt() != null
                && record.createdAt() != null
                && record.lastAccessedAt().isAfter(record.createdAt())) {
            return true;
        }
        return record.metadataJson() != null && record.metadataJson().contains("\"verified\":true");
    }

    private MemoryRecord saveMemory(
            String userId,
            String agentName,
            @Nullable String projectId,
            String scope,
            String factText,
            double confidence,
            double correctionBoost,
            double halfLifeDays,
            @Nullable Map<String, Object> metadata) {
        requireNonBlank(userId, "userId");
        requireNonBlank(factText, "factText");
        String uid = userId.trim();
        String trimmed = factText.trim();
        if (MemoryMessageFilter.containsSensitiveSecret(trimmed)) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Memory fact must not contain sensitive secrets or credentials");
        }
        String safeAgent = normalizeAgent(agentName);
        double safeConf = clamp(confidence, 0.1, 1.0);
        double safeBoost = Math.max(0.0, correctionBoost);
        double safeHalfLife = halfLifeDays > 0.0 ? halfLifeDays : defaultHalfLifeDays;

        String lockKey = buildScopeLockKey(uid, safeAgent, projectId, scope);
        ReentrantLock lock = scopeLocks.computeIfAbsent(lockKey, k -> new ReentrantLock());
        lock.lock();
        try {
            List<MemoryRecord> existingList = "project".equals(scope)
                    ? memoryRepository.listByProject(uid, projectId)
                    : memoryRepository.listGlobal(uid, safeAgent);
            for (MemoryRecord existing : existingList) {
                if (existing.factText() != null && existing.factText().trim().equalsIgnoreCase(trimmed)) {
                    double mergedConf = Math.max(existing.confidence(), safeConf);
                    double mergedBoost = Math.max(existing.correctionBoost(), safeBoost);
                    memoryRepository.updateFact(existing.id(), uid, trimmed, mergedConf, mergedBoost);
                    memoryRepository.touchAccessed(existing.id(), clock.instant());
                    accessCounts.merge(existing.id(), 1, Integer::sum);
                    return requireOwnedMemory(uid, existing.id());
                }
            }

            Instant now = clock.instant();
            String id = UUID.randomUUID().toString();
            String metaJson = (metadata == null || metadata.isEmpty()) ? "{}" : JsonUtils.toJson(metadata);
            MemoryRecord record = new MemoryRecord(
                    id,
                    uid,
                    safeAgent,
                    projectId,
                    scope,
                    trimmed,
                    safeConf,
                    safeBoost,
                    safeHalfLife,
                    now,
                    metaJson,
                    now,
                    now);
            memoryRepository.create(record);
            accessCounts.put(id, 1);
            evictOverCapacityLocked(uid, safeAgent, projectId, scope, now);
            return record;
        } finally {
            lock.unlock();
        }
    }

    private int evictOverCapacityLocked(
            String userId, String agentName, @Nullable String projectId, String scope, Instant now) {
        List<MemoryRecord> current = "project".equals(scope)
                ? memoryRepository.listByProject(userId, projectId)
                : memoryRepository.listGlobal(userId, normalizeAgent(agentName));
        List<String> evictIds =
                FactEvictionScorer.selectEvictionIds(current, maxFactsPerScope, now, defaultHalfLifeDays);
        if (evictIds.isEmpty()) {
            return 0;
        }
        int deleted = memoryRepository.deleteByIds(evictIds);
        for (String id : evictIds) {
            accessCounts.remove(id);
        }
        log.info("Evicted {} decayed memory facts for userId={} scope={}", deleted, userId, scope);
        return deleted;
    }

    private List<MemoryRecord> filterRankAndTouch(
            List<MemoryRecord> candidates, @Nullable String query, int topK, boolean renewAccess) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        int limit = Math.max(1, topK);
        Instant now = clock.instant();
        String trimmedQuery = query == null ? "" : query.trim();

        List<MemoryRecord> ranked;
        if (trimmedQuery.isEmpty() || "*".equals(trimmedQuery)) {
            ranked = sortByScoreDesc(candidates, now).stream().limit(limit).toList();
        } else {
            String lowerQuery = trimmedQuery.toLowerCase(Locale.ROOT);
            List<String> terms = TextSearchTokenizer.tokenize(trimmedQuery);
            List<ScoredMemory> matched = new ArrayList<>();
            for (MemoryRecord rec : candidates) {
                double relevance = computeMemoryMatch(rec.factText(), lowerQuery, terms);
                if (relevance > 0.0) {
                    double decayScore = FactEvictionScorer.score(rec, now, defaultHalfLifeDays);
                    matched.add(new ScoredMemory(rec, decayScore * (1.0 + relevance * 2.0)));
                }
            }
            ranked = matched.stream()
                    .sorted(Comparator.comparingDouble(ScoredMemory::rankScore).reversed())
                    .limit(limit)
                    .map(ScoredMemory::record)
                    .toList();
        }

        if (renewAccess && !ranked.isEmpty()) {
            List<MemoryRecord> touched = new ArrayList<>(ranked.size());
            for (MemoryRecord rec : ranked) {
                memoryRepository.touchAccessed(rec.id(), now);
                accessCounts.merge(rec.id(), 1, Integer::sum);
                touched.add(memoryRepository.findById(rec.id()).orElse(rec));
            }
            return List.copyOf(touched);
        }
        return List.copyOf(ranked);
    }

    private static double computeMemoryMatch(String factText, String lowerQuery, List<String> terms) {
        if (factText == null || factText.isBlank()) {
            return 0.0;
        }
        String lowerFact = factText.toLowerCase(Locale.ROOT);
        double score = 0.0;
        if (lowerFact.contains(lowerQuery)) {
            score += 0.6;
        }
        if (!terms.isEmpty()) {
            int hits = 0;
            for (String term : terms) {
                if (lowerFact.contains(term)) {
                    hits++;
                }
            }
            score += 0.4 * ((double) hits / terms.size());
        }
        return score;
    }

    @Nullable
    private ProjectRecord validateProjectOwnership(String userId, String projectId) {
        if (projectRepository == null) {
            return null;
        }
        ProjectRecord project = projectRepository
                .findById(projectId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Project not found: " + projectId));
        if (!Objects.equals(userId, project.userId())) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN, "Cross-project memory access denied for projectId=" + projectId);
        }
        return project;
    }

    private void requireProjectMemoryEnabled(String userId, String projectId) {
        ProjectRecord project = validateProjectOwnership(userId, projectId);
        if (project != null && !project.memoryEnabled()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Project memory is disabled for project: " + projectId);
        }
    }

    private MemoryRecord requireOwnedMemory(String userId, String memoryId) {
        MemoryRecord record = memoryRepository
                .findById(memoryId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Memory not found: " + memoryId));
        if (!Objects.equals(userId, record.userId())) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Cross-user memory access denied: " + memoryId);
        }
        return record;
    }

    private List<MemoryRecord> sortByScoreDesc(List<MemoryRecord> records, Instant now) {
        return records.stream()
                .sorted(Comparator.comparingDouble(
                                (MemoryRecord r) -> FactEvictionScorer.score(r, now, defaultHalfLifeDays))
                        .reversed())
                .toList();
    }

    private static String buildScopeLockKey(String userId, String agentName, @Nullable String projectId, String scope) {
        if ("project".equals(scope)) {
            return userId + "::project::" + (projectId == null ? "" : projectId);
        }
        return userId + "::global::" + normalizeAgent(agentName);
    }

    private static String normalizeAgent(@Nullable String agentName) {
        return (agentName == null || agentName.isBlank())
                ? "default"
                : agentName.trim().toLowerCase(Locale.ROOT);
    }

    private static void requireNonBlank(@Nullable String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, fieldName + " must not be blank");
        }
    }

    private static double clamp(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        virtualExecutor.shutdownNow();
    }

    private record ScoredMemory(MemoryRecord record, double rankScore) {}

    private record ValidatedImportItem(
            String agentName,
            String factText,
            double confidence,
            double correctionBoost,
            double halfLifeDays,
            Map<String, Object> metadata) {}

    public record ImportMemoryItem(
            @Nullable String agentName,
            String factText,
            @Nullable Double confidence,
            @Nullable Double correctionBoost,
            @Nullable Double halfLifeDays,
            @Nullable Map<String, Object> metadata) {}

    public record ImportMemoryResult(
            String mode, int deletedCount, int importedCount, int totalCount, List<MemoryRecord> items) {}
}
