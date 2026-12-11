package com.waker.runtime.team;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmPriorityContext;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.harness.agent.HarnessAgent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

/**
 * Multi-employee collaborative task orchestrator supporting DAG topological layering,
 * virtual-thread parallel execution per layer, explicit handoff ledgers, strict session isolation,
 * and anti-self-review independent peer review loops.
 */
public class EmployeeTeamOrchestrator implements AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(EmployeeTeamOrchestrator.class);

    private final DigitalEmployeeRegistry employeeRegistry;
    private final DigitalEmployeeAgentFactory agentFactory;
    private final IndependentReviewerSelector reviewerSelector;
    private final ConcurrentHashMap<String, TeamExecutionResult> taskStore = new ConcurrentHashMap<>();
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public EmployeeTeamOrchestrator(
            DigitalEmployeeRegistry employeeRegistry,
            DigitalEmployeeAgentFactory agentFactory,
            IndependentReviewerSelector reviewerSelector) {
        this.employeeRegistry = Objects.requireNonNull(employeeRegistry, "employeeRegistry must not be null");
        this.agentFactory = Objects.requireNonNull(agentFactory, "agentFactory must not be null");
        this.reviewerSelector = Objects.requireNonNull(reviewerSelector, "reviewerSelector must not be null");
    }

    public TeamExecutionResult executePlan(TeamTaskPlan plan) {
        Objects.requireNonNull(plan, "plan must not be null");
        if (plan.title().isBlank() || plan.objective().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Team task title and objective must not be blank");
        }
        if (plan.subtasks().isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Team task must contain at least one subtask");
        }

        String coordinatorId = resolveActiveEmployeeId(
                plan.coordinatorEmployeeId() != null
                        ? plan.coordinatorEmployeeId()
                        : employeeRegistry.defaultEmployeeId());

        String taskId = plan.taskId() != null
                ? plan.taskId()
                : "team-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String sessionId = plan.sessionId() != null ? plan.sessionId() : "ses-" + taskId;
        Instant createdAt = Instant.now();

        List<ResolvedSubtask> resolvedSubtasks = resolveAndValidateSubtasks(plan, taskId);
        List<List<ResolvedSubtask>> layers = computeTopologicalLayers(resolvedSubtasks);

        List<TeamHandoffRecord> handoffs = new CopyOnWriteArrayList<>();
        List<TeamTimelineItem> timeline = new CopyOnWriteArrayList<>();

        timeline.add(new TeamTimelineItem(
                createdAt,
                "task.created",
                "employee:" + coordinatorId,
                "Created team collaboration task '" + plan.title() + "' with " + resolvedSubtasks.size() + " subtasks",
                Map.of("task_id", taskId, "session_id", sessionId)));

        for (ResolvedSubtask st : resolvedSubtasks) {
            handoffs.add(new TeamHandoffRecord(
                    nextId("hoff"),
                    taskId,
                    st.subtaskId(),
                    coordinatorId,
                    st.assigneeEmployeeId(),
                    TeamHandoffType.DELEGATE,
                    Map.of(
                            "title", st.title(),
                            "depends_on", st.dependsOn(),
                            "reviewer_employee_id", st.reviewerEmployeeId() == null ? "" : st.reviewerEmployeeId(),
                            "sub_session_id", st.subSessionId()),
                    Instant.now()));
            timeline.add(new TeamTimelineItem(
                    Instant.now(),
                    "subtask.delegated",
                    "employee:" + coordinatorId,
                    "Delegated '" + st.title() + "' to " + st.assigneeEmployeeId(),
                    Map.of(
                            "subtask_id", st.subtaskId(),
                            "assignee", st.assigneeEmployeeId(),
                            "reviewer", st.reviewerEmployeeId() == null ? "" : st.reviewerEmployeeId())));
        }

        // Persist initial RUNNING snapshot
        Map<String, TeamSubtaskResult> resultMap = new ConcurrentHashMap<>();
        for (ResolvedSubtask st : resolvedSubtasks) {
            resultMap.put(
                    st.subtaskId(),
                    new TeamSubtaskResult(
                            st.subtaskId(),
                            st.title(),
                            st.description(),
                            st.assigneeEmployeeId(),
                            st.reviewerEmployeeId(),
                            TeamSubtaskStatus.PENDING,
                            st.dependsOn(),
                            st.subSessionId(),
                            "",
                            null,
                            List.of(),
                            0,
                            st.orderIndex(),
                            null,
                            null));
        }

        saveSnapshot(
                plan,
                taskId,
                sessionId,
                coordinatorId,
                TeamTaskStatus.RUNNING,
                "",
                resultMap,
                handoffs,
                timeline,
                createdAt);

        TraceContext parentTrace = TraceContext.current();

        for (int layerIdx = 0; layerIdx < layers.size(); layerIdx++) {
            List<ResolvedSubtask> layer = layers.get(layerIdx);
            for (ResolvedSubtask st : layer) {
                for (String depId : st.dependsOn()) {
                    TeamSubtaskResult upstream = resultMap.get(depId);
                    if (upstream != null) {
                        handoffs.add(new TeamHandoffRecord(
                                nextId("hoff"),
                                taskId,
                                st.subtaskId(),
                                upstream.assigneeEmployeeId(),
                                st.assigneeEmployeeId(),
                                TeamHandoffType.HANDOFF,
                                Map.of(
                                        "from_subtask_id", upstream.subtaskId(),
                                        "from_title", upstream.title(),
                                        "output_preview", truncate(upstream.outputSummary(), 500)),
                                Instant.now()));
                        timeline.add(new TeamTimelineItem(
                                Instant.now(),
                                "subtask.handoff",
                                "employee:" + upstream.assigneeEmployeeId(),
                                "Handed off '" + upstream.title() + "' output to " + st.assigneeEmployeeId(),
                                Map.of("from_subtask_id", upstream.subtaskId(), "to_subtask_id", st.subtaskId())));
                    }
                }
            }

            List<Future<TeamSubtaskResult>> futures = new ArrayList<>(layer.size());
            for (ResolvedSubtask st : layer) {
                futures.add(virtualExecutor.submit(
                        parentTrace.wrap(() -> runSingleSubtask(plan, taskId, st, resultMap, handoffs, timeline))));
            }

            for (Future<TeamSubtaskResult> future : futures) {
                try {
                    TeamSubtaskResult completed = future.get();
                    resultMap.put(completed.subtaskId(), completed);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new WakerException(ErrorCode.INTERNAL_ERROR, "Team execution interrupted", ex);
                } catch (Exception ex) {
                    throw new WakerException(
                            ErrorCode.INTERNAL_ERROR,
                            "Unexpected team subtask execution failure: " + ex.getMessage(),
                            ex);
                }
            }
        }

        List<TeamSubtaskResult> orderedResults = resultMap.values().stream()
                .sorted(Comparator.comparingInt(TeamSubtaskResult::orderIndex))
                .toList();

        boolean allCompleted = orderedResults.stream().allMatch(r -> r.status() == TeamSubtaskStatus.COMPLETED);
        TeamTaskStatus finalStatus = allCompleted ? TeamTaskStatus.COMPLETED : TeamTaskStatus.FAILED;
        String summary = orderedResults.stream()
                .map(r -> String.format(
                        Locale.ROOT,
                        "- [%s] %s (%s): %s",
                        r.assigneeEmployeeId(),
                        r.title(),
                        r.status().name().toLowerCase(Locale.ROOT),
                        truncate(r.outputSummary(), 180)))
                .collect(Collectors.joining("\n"));

        timeline.add(new TeamTimelineItem(
                Instant.now(),
                "task.completed",
                "employee:" + coordinatorId,
                "Team collaboration task finished with status " + finalStatus,
                Map.of("status", finalStatus.name(), "subtask_count", orderedResults.size())));

        return saveSnapshot(
                plan, taskId, sessionId, coordinatorId, finalStatus, summary, resultMap, handoffs, timeline, createdAt);
    }

    public PeerReviewResult reviewArtifact(
            String taskId,
            String subtaskId,
            String assigneeEmployeeId,
            String requestedReviewerId,
            String objective,
            String acceptanceCriteria,
            String artifactText,
            PriorityLlmLimiter.Priority priority) {
        String cleanAssignee = resolveActiveEmployeeId(assigneeEmployeeId);
        TeamSubtaskSpec spec = new TeamSubtaskSpec(
                subtaskId,
                objective == null ? "Artifact Review" : objective,
                acceptanceCriteria == null ? "" : acceptanceCriteria,
                cleanAssignee,
                requestedReviewerId,
                List.of(),
                acceptanceCriteria == null || acceptanceCriteria.isBlank()
                        ? List.of()
                        : List.of(acceptanceCriteria.trim()),
                true);
        DigitalEmployeeProfile reviewer = reviewerSelector.selectReviewer(cleanAssignee, requestedReviewerId, spec);

        String resolvedTaskId = (taskId == null || taskId.isBlank()) ? "adhoc" : taskId.trim();
        String resolvedSubId = (subtaskId == null || subtaskId.isBlank()) ? "artifact" : subtaskId.trim();
        String reviewSessionId = "review:" + resolvedTaskId + ":" + resolvedSubId + ":round-1-" + shortRandom();
        PriorityLlmLimiter.Priority effectivePriority =
                priority == null ? PriorityLlmLimiter.Priority.FOREGROUND : priority;

        String reviewPrompt = buildReviewPrompt(
                objective == null ? "Evaluate submitted artifact" : objective,
                resolvedSubId,
                acceptanceCriteria == null ? "Verify accuracy, completeness, and safety." : acceptanceCriteria,
                spec.acceptanceCriteria(),
                cleanAssignee,
                artifactText == null ? "" : artifactText);

        String rawReply =
                invokeEmployee(reviewer.employeeId(), reviewSessionId, "system", reviewPrompt, effectivePriority);
        return PeerReviewResponseParser.parse(rawReply, reviewer.employeeId(), reviewSessionId, 1);
    }

    public Optional<TeamExecutionResult> findTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(taskStore.get(taskId.trim()));
    }

    public TeamExecutionResult requireTask(String taskId, String callerUserId, boolean isAdmin) {
        TeamExecutionResult result = findTask(taskId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Team task not found: " + taskId));
        if (!isAdmin && !Objects.equals(callerUserId, result.userId())) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Team task belongs to another user: " + taskId);
        }
        return result;
    }

    public List<TeamExecutionResult> listTasks(String callerUserId, boolean isAdmin) {
        return taskStore.values().stream()
                .filter(t -> isAdmin || Objects.equals(callerUserId, t.userId()))
                .sorted(Comparator.comparing(TeamExecutionResult::createdAt).reversed())
                .toList();
    }

    private TeamSubtaskResult runSingleSubtask(
            TeamTaskPlan plan,
            String taskId,
            ResolvedSubtask st,
            Map<String, TeamSubtaskResult> resultMap,
            List<TeamHandoffRecord> handoffs,
            List<TeamTimelineItem> timeline) {
        Instant startedAt = Instant.now();

        for (String depId : st.dependsOn()) {
            TeamSubtaskResult dep = resultMap.get(depId);
            if (dep == null || dep.status() != TeamSubtaskStatus.COMPLETED) {
                return new TeamSubtaskResult(
                        st.subtaskId(),
                        st.title(),
                        st.description(),
                        st.assigneeEmployeeId(),
                        st.reviewerEmployeeId(),
                        TeamSubtaskStatus.FAILED,
                        st.dependsOn(),
                        st.subSessionId(),
                        "Skipped because upstream dependency '" + depId + "' did not complete successfully",
                        null,
                        List.of(),
                        0,
                        st.orderIndex(),
                        startedAt,
                        Instant.now());
            }
        }

        String basePrompt = buildSubtaskPrompt(plan.objective(), st, resultMap);
        String prompt = basePrompt;
        List<PeerReviewResult> reviewHistory = new ArrayList<>();
        PeerReviewResult latestReview = null;
        String latestOutput = "";

        int maxRounds = st.requireReview() ? plan.maxReviewRounds() : 1;
        for (int round = 1; round <= maxRounds; round++) {
            timeline.add(new TeamTimelineItem(
                    Instant.now(),
                    "subtask.execution.started",
                    "employee:" + st.assigneeEmployeeId(),
                    "Executing subtask '" + st.title() + "' (attempt " + round + ")",
                    Map.of("subtask_id", st.subtaskId(), "sub_session_id", st.subSessionId(), "attempt", round)));

            latestOutput =
                    invokeEmployee(st.assigneeEmployeeId(), st.subSessionId(), plan.userId(), prompt, plan.priority());

            if (!st.requireReview()) {
                return new TeamSubtaskResult(
                        st.subtaskId(),
                        st.title(),
                        st.description(),
                        st.assigneeEmployeeId(),
                        st.reviewerEmployeeId(),
                        TeamSubtaskStatus.COMPLETED,
                        st.dependsOn(),
                        st.subSessionId(),
                        latestOutput,
                        null,
                        List.of(),
                        0,
                        st.orderIndex(),
                        startedAt,
                        Instant.now());
            }

            // Independent peer review in an isolated reviewSessionId (no assignee internal chain)
            String reviewerId = st.reviewerEmployeeId();
            if (Objects.equals(reviewerId, st.assigneeEmployeeId())) {
                throw new WakerException(
                        ErrorCode.CONFLICT,
                        "Self-review violation detected at execution time for " + st.assigneeEmployeeId());
            }

            handoffs.add(new TeamHandoffRecord(
                    nextId("hoff"),
                    taskId,
                    st.subtaskId(),
                    st.assigneeEmployeeId(),
                    reviewerId,
                    TeamHandoffType.REVIEW_REQUEST,
                    Map.of("round", round, "output_preview", truncate(latestOutput, 400)),
                    Instant.now()));

            String reviewSessionId = "review:" + taskId + ":" + st.subtaskId() + ":round-" + round;
            String reviewPrompt = buildReviewPrompt(
                    plan.objective(),
                    st.title(),
                    st.description(),
                    st.acceptanceCriteria(),
                    st.assigneeEmployeeId(),
                    latestOutput);

            String rawReview =
                    invokeEmployee(reviewerId, reviewSessionId, plan.userId(), reviewPrompt, plan.priority());
            PeerReviewResult review = PeerReviewResponseParser.parse(rawReview, reviewerId, reviewSessionId, round);
            reviewHistory.add(review);
            latestReview = review;

            handoffs.add(new TeamHandoffRecord(
                    nextId("hoff"),
                    taskId,
                    st.subtaskId(),
                    reviewerId,
                    st.assigneeEmployeeId(),
                    TeamHandoffType.REVIEW_FEEDBACK,
                    Map.of(
                            "round", round,
                            "verdict", review.verdict().name(),
                            "score", review.score(),
                            "issues", review.issues(),
                            "comment", review.comment(),
                            "review_session_id", reviewSessionId),
                    Instant.now()));
            timeline.add(new TeamTimelineItem(
                    Instant.now(),
                    "subtask.reviewed",
                    "employee:" + reviewerId,
                    "Review round " + round + " verdict=" + review.verdict() + " score=" + review.score(),
                    Map.of(
                            "subtask_id", st.subtaskId(),
                            "verdict", review.verdict().name(),
                            "review_session_id", reviewSessionId)));

            if (review.verdict() == PeerReviewVerdict.APPROVED) {
                return new TeamSubtaskResult(
                        st.subtaskId(),
                        st.title(),
                        st.description(),
                        st.assigneeEmployeeId(),
                        reviewerId,
                        TeamSubtaskStatus.COMPLETED,
                        st.dependsOn(),
                        st.subSessionId(),
                        latestOutput,
                        latestReview,
                        reviewHistory,
                        round,
                        st.orderIndex(),
                        startedAt,
                        Instant.now());
            }

            if (review.verdict() == PeerReviewVerdict.REJECTED || round >= maxRounds) {
                return new TeamSubtaskResult(
                        st.subtaskId(),
                        st.title(),
                        st.description(),
                        st.assigneeEmployeeId(),
                        reviewerId,
                        TeamSubtaskStatus.FAILED,
                        st.dependsOn(),
                        st.subSessionId(),
                        latestOutput,
                        latestReview,
                        reviewHistory,
                        round,
                        st.orderIndex(),
                        startedAt,
                        Instant.now());
            }

            // CHANGES_REQUESTED and more rounds remain: send actionable revision guidance to assignee
            prompt = buildReworkPrompt(basePrompt, round, reviewerId, review);
        }

        return new TeamSubtaskResult(
                st.subtaskId(),
                st.title(),
                st.description(),
                st.assigneeEmployeeId(),
                st.reviewerEmployeeId(),
                TeamSubtaskStatus.FAILED,
                st.dependsOn(),
                st.subSessionId(),
                latestOutput,
                latestReview,
                reviewHistory,
                reviewHistory.size(),
                st.orderIndex(),
                startedAt,
                Instant.now());
    }

    private String invokeEmployee(
            String employeeId, String sessionId, String userId, String prompt, PriorityLlmLimiter.Priority priority) {
        HarnessAgent agent = agentFactory.getOrCreateAgent(employeeId);
        RuntimeContext runtimeContext = RuntimeContext.builder()
                .sessionId(sessionId)
                .userId(userId == null ? "system" : userId)
                .build();
        PriorityLlmLimiter.Priority effectivePriority =
                priority == null ? PriorityLlmLimiter.Priority.FOREGROUND : priority;

        Msg reply = LlmPriorityContext.withPriority(effectivePriority, () -> agent.call(prompt, runtimeContext)
                .contextWrite(LlmPriorityContext.reactorContext(effectivePriority))
                .block());
        return reply == null || reply.getTextContent() == null
                ? ""
                : reply.getTextContent().trim();
    }

    private List<ResolvedSubtask> resolveAndValidateSubtasks(TeamTaskPlan plan, String taskId) {
        List<TeamSubtaskSpec> specs = plan.subtasks();
        List<String> generatedIds = new ArrayList<>(specs.size());
        Map<Integer, String> idxToId = new HashMap<>();
        Map<String, String> titleToId = new HashMap<>();
        Set<String> seenIds = new HashSet<>();

        for (int i = 0; i < specs.size(); i++) {
            TeamSubtaskSpec spec = specs.get(i);
            if (spec.title().isBlank() || spec.description().isBlank()) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT,
                        "Subtask at index " + i + " must have non-blank title and description");
            }
            String subId = spec.subtaskId() != null ? spec.subtaskId() : "sub-" + (i + 1);
            if (!seenIds.add(subId)) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Duplicate subtaskId: " + subId);
            }
            generatedIds.add(subId);
            idxToId.put(i, subId);
            titleToId.put(spec.title(), subId);
        }

        List<ResolvedSubtask> resolved = new ArrayList<>(specs.size());
        for (int i = 0; i < specs.size(); i++) {
            TeamSubtaskSpec spec = specs.get(i);
            String subId = generatedIds.get(i);
            String assigneeId = spec.assigneeEmployeeId() != null
                    ? resolveActiveEmployeeId(spec.assigneeEmployeeId())
                    : selectBestEmployeeId(spec.title() + " " + spec.description());

            String reviewerId = null;
            if (spec.requireReview() || spec.reviewerEmployeeId() != null) {
                DigitalEmployeeProfile reviewer =
                        reviewerSelector.selectReviewer(assigneeId, spec.reviewerEmployeeId(), spec);
                reviewerId = reviewer.employeeId();
            }

            List<String> deps = resolveDependencies(spec.dependsOn(), i, subId, idxToId, titleToId, seenIds);
            String subSessionId = "team:" + taskId + ":" + subId;

            resolved.add(new ResolvedSubtask(
                    subId,
                    spec.title(),
                    spec.description(),
                    assigneeId,
                    reviewerId,
                    deps,
                    spec.acceptanceCriteria(),
                    spec.requireReview(),
                    subSessionId,
                    i));
        }
        return resolved;
    }

    private List<String> resolveDependencies(
            List<String> rawDeps,
            int currentIdx,
            String currentId,
            Map<Integer, String> idxToId,
            Map<String, String> titleToId,
            Set<String> validIds) {
        if (rawDeps == null || rawDeps.isEmpty()) {
            return List.of();
        }
        Set<String> resolved = new LinkedHashSet<>();
        for (String raw : rawDeps) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String key = raw.trim();
            String targetId;
            if (validIds.contains(key)) {
                targetId = key;
            } else if (titleToId.containsKey(key)) {
                targetId = titleToId.get(key);
            } else if (key.matches("\\d+") && idxToId.containsKey(Integer.parseInt(key))) {
                targetId = idxToId.get(Integer.parseInt(key));
            } else {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT,
                        "Unknown dependency reference '" + key + "' in subtask index " + currentIdx);
            }
            if (Objects.equals(targetId, currentId)) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Subtask '" + currentId + "' cannot depend on itself");
            }
            resolved.add(targetId);
        }
        return List.copyOf(resolved);
    }

    static List<List<ResolvedSubtask>> computeTopologicalLayers(List<ResolvedSubtask> subtasks) {
        Map<String, ResolvedSubtask> byId = new LinkedHashMap<>();
        for (ResolvedSubtask st : subtasks) {
            byId.put(st.subtaskId(), st);
        }
        Set<String> remaining = new LinkedHashSet<>(byId.keySet());
        Set<String> completed = new HashSet<>();
        List<List<ResolvedSubtask>> layers = new ArrayList<>();

        while (!remaining.isEmpty()) {
            List<ResolvedSubtask> ready = remaining.stream()
                    .map(byId::get)
                    .filter(st -> completed.containsAll(st.dependsOn()))
                    .sorted(Comparator.comparingInt(ResolvedSubtask::orderIndex))
                    .toList();
            if (ready.isEmpty()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Cycle detected in team subtask dependencies");
            }
            layers.add(ready);
            for (ResolvedSubtask st : ready) {
                remaining.remove(st.subtaskId());
                completed.add(st.subtaskId());
            }
        }
        return layers;
    }

    private String resolveActiveEmployeeId(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "employeeId must not be blank");
        }
        DigitalEmployeeProfile profile = employeeRegistry
                .findById(employeeId.trim())
                .orElseThrow(
                        () -> new WakerException(ErrorCode.NOT_FOUND, "Digital employee not found: " + employeeId));
        if (!profile.enabled()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Digital employee is disabled: " + employeeId);
        }
        return profile.employeeId();
    }

    private String selectBestEmployeeId(String queryText) {
        List<DigitalEmployeeProfile> enabled = employeeRegistry.findEnabled();
        if (enabled.isEmpty()) {
            throw new WakerException(ErrorCode.CONFLICT, "No enabled digital employees available for team task");
        }
        String lowered = queryText.toLowerCase(Locale.ROOT);
        return enabled.stream()
                .sorted(Comparator.comparingInt((DigitalEmployeeProfile p) -> -scoreAssignee(p, lowered))
                        .thenComparing(DigitalEmployeeProfile::employeeId))
                .findFirst()
                .orElseThrow()
                .employeeId();
    }

    private static int scoreAssignee(DigitalEmployeeProfile p, String loweredQuery) {
        int score = 0;
        List<String> keywords = new ArrayList<>();
        keywords.add(p.role());
        keywords.add(p.name());
        keywords.addAll(p.skills());
        keywords.addAll(p.allowedTools());
        for (String kw : keywords) {
            if (kw == null || kw.isBlank()) {
                continue;
            }
            String token = kw.trim().toLowerCase(Locale.ROOT);
            if (loweredQuery.contains(token)) {
                score += 5;
            }
            for (String part : token.split("[\\s_-]+")) {
                if (part.length() >= 3 && loweredQuery.contains(part)) {
                    score += 2;
                }
            }
        }
        return score;
    }

    private static String buildSubtaskPrompt(
            String objective, ResolvedSubtask st, Map<String, TeamSubtaskResult> resultMap) {
        StringBuilder sb = new StringBuilder();
        sb.append("Collaborative Objective: ").append(objective).append('\n');
        sb.append("Your Subtask: ").append(st.title()).append('\n');
        sb.append("Instructions: ").append(st.description()).append('\n');
        if (!st.acceptanceCriteria().isEmpty()) {
            sb.append("Acceptance Criteria:\n");
            for (String criterion : st.acceptanceCriteria()) {
                sb.append("- ").append(criterion).append('\n');
            }
        }
        if (!st.dependsOn().isEmpty()) {
            sb.append("\nUpstream Handoff Artifacts:\n");
            for (String depId : st.dependsOn()) {
                TeamSubtaskResult upstream = resultMap.get(depId);
                if (upstream != null) {
                    sb.append("- From subtask '")
                            .append(upstream.title())
                            .append("' (assignee: ")
                            .append(upstream.assigneeEmployeeId())
                            .append("):\n")
                            .append(upstream.outputSummary())
                            .append('\n');
                }
            }
        }
        return sb.toString().trim();
    }

    private static String buildReviewPrompt(
            String objective,
            String subtaskTitle,
            String subtaskDescription,
            List<String> acceptanceCriteria,
            String assigneeEmployeeId,
            String artifactText) {
        StringBuilder sb = new StringBuilder();
        sb.append(
                "You are acting as an Independent Peer Reviewer. Evaluate the submitted deliverable strictly and objectively.\n");
        sb.append("Main Objective: ").append(objective).append('\n');
        sb.append("Subtask Title: ").append(subtaskTitle).append('\n');
        sb.append("Subtask Requirements: ").append(subtaskDescription).append('\n');
        if (acceptanceCriteria != null && !acceptanceCriteria.isEmpty()) {
            sb.append("Acceptance Criteria:\n");
            for (String criterion : acceptanceCriteria) {
                sb.append("- ").append(criterion).append('\n');
            }
        }
        sb.append("Assignee Employee: ").append(assigneeEmployeeId).append('\n');
        sb.append("Submitted Deliverable:\n").append(artifactText).append("\n\n");
        sb.append("Respond ONLY with a valid JSON object using this schema:\n");
        sb.append(
                "{\"verdict\":\"APPROVED|CHANGES_REQUESTED|REJECTED\",\"score\":0,\"issues\":[\"...\"],\"comment\":\"...\"}");
        return sb.toString();
    }

    private static String buildReworkPrompt(String basePrompt, int round, String reviewerId, PeerReviewResult review) {
        StringBuilder sb = new StringBuilder(basePrompt);
        sb.append("\n\nIndependent Peer Review Feedback (Round ")
                .append(round)
                .append(", reviewer ")
                .append(reviewerId)
                .append("):\n");
        sb.append("- Verdict: ").append(review.verdict()).append('\n');
        sb.append("- Score: ").append(review.score()).append('\n');
        if (!review.issues().isEmpty()) {
            sb.append("- Issues to resolve:\n");
            for (String issue : review.issues()) {
                sb.append("  * ").append(issue).append('\n');
            }
        }
        if (!review.comment().isBlank()) {
            sb.append("- Reviewer Comment: ").append(review.comment()).append('\n');
        }
        sb.append("Please revise your deliverable to address every issue above and return a complete updated output.");
        return sb.toString();
    }

    private TeamExecutionResult saveSnapshot(
            TeamTaskPlan plan,
            String taskId,
            String sessionId,
            String coordinatorId,
            TeamTaskStatus status,
            String summary,
            Map<String, TeamSubtaskResult> resultMap,
            List<TeamHandoffRecord> handoffs,
            List<TeamTimelineItem> timeline,
            Instant createdAt) {
        List<TeamSubtaskResult> orderedSubtasks = resultMap.values().stream()
                .sorted(Comparator.comparingInt(TeamSubtaskResult::orderIndex))
                .toList();
        List<TeamHandoffRecord> handoffsSnapshot = List.copyOf(handoffs);
        List<TeamTimelineItem> timelineSnapshot = List.copyOf(timeline);
        TeamExecutionResult snapshot = new TeamExecutionResult(
                taskId,
                sessionId,
                plan.userId(),
                plan.title(),
                plan.objective(),
                coordinatorId,
                status,
                summary,
                orderedSubtasks,
                handoffsSnapshot,
                timelineSnapshot,
                createdAt,
                Instant.now());
        taskStore.put(taskId, snapshot);
        return snapshot;
    }

    private static String nextId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String shortRandom() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        virtualExecutor.shutdownNow();
    }

    record ResolvedSubtask(
            String subtaskId,
            String title,
            String description,
            String assigneeEmployeeId,
            String reviewerEmployeeId,
            List<String> dependsOn,
            List<String> acceptanceCriteria,
            boolean requireReview,
            String subSessionId,
            int orderIndex) {}
}
