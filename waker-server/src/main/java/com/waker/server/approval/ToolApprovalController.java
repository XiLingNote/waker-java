package com.waker.server.approval;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.hitl.HitlExecutionResult;
import com.waker.runtime.hitl.HitlExecutionService;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.approval.ToolApprovalRepository;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for HITL high-risk tool approval lifecycle ({@code /api/approvals}):
 * pending listing, session lookup, approval/rejection resumption, expiry sweep, and guarded execution.
 */
@RestController
@RequestMapping("/api/approvals")
public final class ToolApprovalController {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ToolApprovalRepository approvalRepository;
    private final HitlExecutionService hitlExecutionService;

    public ToolApprovalController(
            ToolApprovalRepository approvalRepository, HitlExecutionService hitlExecutionService) {
        this.approvalRepository = Objects.requireNonNull(approvalRepository, "approvalRepository must not be null");
        this.hitlExecutionService =
                Objects.requireNonNull(hitlExecutionService, "hitlExecutionService must not be null");
    }

    @GetMapping
    public Map<String, Object> listPending(@RequestParam(name = "session_id", required = false) String sessionId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (sessionId != null && !sessionId.isBlank()) {
            List<ToolApprovalResponse> items = getScopedSessionApprovals(sessionId.trim(), user).stream()
                    .filter(r -> "pending".equalsIgnoreCase(r.status()))
                    .map(ToolApprovalResponse::from)
                    .toList();
            return Map.of("approvals", items, "total", items.size());
        }
        List<ToolApprovalResponse> items = approvalRepository.listPendingByUser(user.userId()).stream()
                .map(ToolApprovalResponse::from)
                .toList();
        return Map.of("approvals", items, "total", items.size());
    }

    @GetMapping("/session/{sessionId}")
    public Map<String, Object> listBySession(@PathVariable("sessionId") String sessionId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        List<ToolApprovalResponse> items = getScopedSessionApprovals(sessionId, user).stream()
                .map(ToolApprovalResponse::from)
                .toList();
        return Map.of("session_id", sessionId, "approvals", items, "total", items.size());
    }

    @PostMapping("/session/{sessionId}/revoke-grants")
    public Map<String, Object> revokeSessionGrants(@PathVariable("sessionId") String sessionId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (sessionId == null || sessionId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "sessionId must not be blank");
        }
        String trimmed = sessionId.trim();
        // Verify ownership if approvals exist for this session; safely returns empty when no grants exist.
        getScopedSessionApprovals(trimmed, user);
        int revokedCount =
                hitlExecutionService.revokeSessionGrants(trimmed, user.isAdmin() ? null : user.userId(), user.userId());
        return Map.of("session_id", trimmed, "revoked_count", revokedCount, "status", "revoked");
    }

    @GetMapping("/{approvalId}")
    public ToolApprovalResponse getApproval(@PathVariable("approvalId") String approvalId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return ToolApprovalResponse.from(requireAuthorizedApproval(approvalId, user));
    }

    @PostMapping("/{approvalId}/approve")
    public ResponseEntity<ExecutionOutcomeResponse> approve(
            @PathVariable("approvalId") String approvalId,
            @RequestBody(required = false) ApprovalDecisionRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        requireAuthorizedApproval(approvalId, user);
        String note = request == null ? "" : request.note();
        HitlExecutionResult outcome = hitlExecutionService.approveAndResume(approvalId, user.userId(), note);
        return toOutcomeEntity(outcome);
    }

    @PostMapping("/{approvalId}/reject")
    public ResponseEntity<ExecutionOutcomeResponse> reject(
            @PathVariable("approvalId") String approvalId,
            @RequestBody(required = false) ApprovalDecisionRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        requireAuthorizedApproval(approvalId, user);
        String note = request == null ? "" : request.note();
        HitlExecutionResult outcome = hitlExecutionService.rejectAndResume(approvalId, user.userId(), note);
        return toOutcomeEntity(outcome);
    }

    @PostMapping("/expire")
    public Map<String, Object> expirePending() {
        AuthContext.requireCurrent();
        int expiredCount = hitlExecutionService.expirePending(Instant.now());
        return Map.of("expired_count", expiredCount);
    }

    @PostMapping("/execute")
    public ResponseEntity<ExecutionOutcomeResponse> executeWithHitl(@RequestBody HitlExecuteRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "prompt must not be blank");
        }
        Set<String> interruptOn = request.interruptOn() == null ? Set.of() : new LinkedHashSet<>(request.interruptOn());
        PriorityLlmLimiter.Priority priority = parsePriority(request.priority());
        HitlExecutionResult outcome = hitlExecutionService.executeWithHitl(
                request.employeeId(), request.sessionId(), user.userId(), request.prompt(), interruptOn, priority);
        return toOutcomeEntity(outcome);
    }

    private List<ToolApprovalRecord> getScopedSessionApprovals(String sessionId, AuthenticatedUser user) {
        List<ToolApprovalRecord> all = approvalRepository.listBySession(sessionId);
        if (user.isAdmin() || all.isEmpty()) {
            return all;
        }
        List<ToolApprovalRecord> owned = all.stream()
                .filter(r -> Objects.equals(user.userId(), r.userId()))
                .toList();
        if (owned.isEmpty()) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN, "Approvals in session '" + sessionId + "' belong to another user");
        }
        return owned;
    }

    private ToolApprovalRecord requireAuthorizedApproval(String approvalId, AuthenticatedUser user) {
        ToolApprovalRecord record = approvalRepository
                .findById(approvalId)
                .orElseThrow(() ->
                        new WakerException(ErrorCode.NOT_FOUND, "Tool approval request not found: " + approvalId));
        if (!user.isAdmin() && !Objects.equals(user.userId(), record.userId())) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN, "Tool approval request belongs to another user: " + approvalId);
        }
        return record;
    }

    private static ResponseEntity<ExecutionOutcomeResponse> toOutcomeEntity(HitlExecutionResult result) {
        ExecutionOutcomeResponse body = ExecutionOutcomeResponse.from(result);
        HttpStatus status = result.requiresApproval()
                ? HttpStatus.valueOf(ErrorCode.TOOL_APPROVAL_REQUIRED.httpStatus())
                : HttpStatus.OK;
        return ResponseEntity.status(status).body(body);
    }

    private static PriorityLlmLimiter.Priority parsePriority(String raw) {
        if (raw == null || raw.isBlank()) {
            return PriorityLlmLimiter.Priority.FOREGROUND;
        }
        try {
            return PriorityLlmLimiter.Priority.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unsupported priority: " + raw);
        }
    }

    private static Map<String, Object> parseToolArgs(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    public record ApprovalDecisionRequest(String note) {}

    public record HitlExecuteRequest(
            @JsonProperty("employee_id") @JsonAlias("employeeId") String employeeId,
            @JsonProperty("session_id") @JsonAlias("sessionId") String sessionId,
            String prompt,
            @JsonProperty("interrupt_on") @JsonAlias("interruptOn") List<String> interruptOn,
            String priority) {}

    public record ToolApprovalResponse(
            String id,
            @JsonProperty("approval_id") String approvalId,
            @JsonProperty("session_id") String sessionId,
            @JsonProperty("run_id") String runId,
            @JsonProperty("employee_id") String employeeId,
            @JsonProperty("user_id") String userId,
            @JsonProperty("tool_call_id") String toolCallId,
            @JsonProperty("tool_name") String toolName,
            @JsonProperty("tool_args") Map<String, Object> toolArgs,
            @JsonProperty("risk_level") String riskLevel,
            String status,
            @JsonProperty("decided_by") String decidedBy,
            @JsonProperty("decision_note") String decisionNote,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("decided_at") Instant decidedAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        static ToolApprovalResponse from(ToolApprovalRecord r) {
            return new ToolApprovalResponse(
                    r.id(),
                    r.id(),
                    r.sessionId(),
                    r.runId(),
                    r.employeeId(),
                    r.userId(),
                    r.toolCallId(),
                    r.toolName(),
                    parseToolArgs(r.toolArgsJson()),
                    r.riskLevel(),
                    r.status(),
                    r.decidedBy(),
                    r.decisionNote(),
                    r.expiresAt(),
                    r.decidedAt(),
                    r.createdAt(),
                    r.updatedAt());
        }
    }

    public record ExecutionOutcomeResponse(
            String code,
            String status,
            @JsonProperty("session_id") String sessionId,
            @JsonProperty("run_id") String runId,
            @JsonProperty("employee_id") String employeeId,
            @JsonProperty("user_id") String userId,
            @JsonProperty("reply_text") String replyText,
            @JsonProperty("tool_executed") boolean toolExecuted,
            @JsonProperty("decided_approval") ToolApprovalResponse decidedApproval,
            @JsonProperty("pending_approvals") List<ToolApprovalResponse> pendingApprovals) {

        static ExecutionOutcomeResponse from(HitlExecutionResult r) {
            String code = r.requiresApproval() ? ErrorCode.TOOL_APPROVAL_REQUIRED.code() : "OK";
            String statusStr =
                    switch (r.status()) {
                        case COMPLETED -> "completed";
                        case APPROVAL_REQUIRED -> "approval_required";
                        case REJECTED -> "rejected";
                    };
            return new ExecutionOutcomeResponse(
                    code,
                    statusStr,
                    r.sessionId(),
                    r.runId(),
                    r.employeeId(),
                    r.userId(),
                    r.replyText(),
                    r.toolExecuted(),
                    r.decidedApproval() == null ? null : ToolApprovalResponse.from(r.decidedApproval()),
                    r.pendingApprovals().stream()
                            .map(ToolApprovalResponse::from)
                            .toList());
        }
    }
}
