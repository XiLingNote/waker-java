package com.waker.runtime.hitl;

import com.waker.storage.approval.ToolApprovalRecord;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/**
 * Carries HITL approval context ({@code sessionId}, {@code runId}, {@code userId}, {@code employeeId},
 * {@code hitlEnabled}, {@code interruptOnTools}) across both ThreadLocal and Project Reactor Contexts,
 * and collects pending {@link ToolApprovalRecord} entries generated during {@code PostReasoningEvent} interception.
 */
public final class HitlApprovalContext {

    public static final String REACTOR_CONTEXT_KEY = "waker.hitl.approval.context";

    private static final ThreadLocal<HitlApprovalContext> CURRENT = new ThreadLocal<>();

    private final String sessionId;
    private final String runId;
    private final String userId;
    private final String employeeId;
    private final boolean hitlEnabled;
    private final Set<String> interruptOnTools;
    private final Set<String> approvedToolCallIds;
    private final Map<String, String> approvedToolFingerprints;
    private final CopyOnWriteArrayList<ToolApprovalRecord> pendingApprovals = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> deniedReasons = new CopyOnWriteArrayList<>();

    private HitlApprovalContext(Builder builder) {
        this.sessionId = hasText(builder.sessionId)
                ? builder.sessionId.trim()
                : "ses-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        this.runId = hasText(builder.runId)
                ? builder.runId.trim()
                : "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        this.userId = hasText(builder.userId) ? builder.userId.trim() : "system";
        this.employeeId = hasText(builder.employeeId) ? builder.employeeId.trim() : null;
        this.hitlEnabled = builder.hitlEnabled;
        this.interruptOnTools = Collections.unmodifiableSet(new LinkedHashSet<>(builder.interruptOnTools));
        this.approvedToolCallIds = Collections.unmodifiableSet(new LinkedHashSet<>(builder.approvedToolCallIds));
        this.approvedToolFingerprints =
                Collections.unmodifiableMap(new LinkedHashMap<>(builder.approvedToolFingerprints));
    }

    public static Builder builder() {
        return new Builder();
    }

    public static HitlApprovalContext current() {
        return CURRENT.get();
    }

    public static HitlApprovalContext resolve(ContextView contextView) {
        if (contextView != null && contextView.hasKey(REACTOR_CONTEXT_KEY)) {
            Object val = contextView.get(REACTOR_CONTEXT_KEY);
            if (val instanceof HitlApprovalContext ctx) {
                return ctx;
            }
        }
        return current();
    }

    public static Context reactorContext(HitlApprovalContext context) {
        Objects.requireNonNull(context, "context must not be null");
        return Context.of(REACTOR_CONTEXT_KEY, context);
    }

    public static <T> T withContext(HitlApprovalContext context, Supplier<T> action) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(action, "action must not be null");
        try (Scope ignored = context.openScope()) {
            return action.get();
        }
    }

    public Scope openScope() {
        HitlApprovalContext previous = CURRENT.get();
        CURRENT.set(this);
        return new Scope(previous);
    }

    public String sessionId() {
        return sessionId;
    }

    public String runId() {
        return runId;
    }

    public String userId() {
        return userId;
    }

    public String employeeId() {
        return employeeId;
    }

    public boolean hitlEnabled() {
        return hitlEnabled;
    }

    public Set<String> interruptOnTools() {
        return interruptOnTools;
    }

    public Set<String> approvedToolCallIds() {
        return approvedToolCallIds;
    }

    public boolean isApprovedToolCallId(String toolCallId) {
        return toolCallId != null && approvedToolCallIds.contains(toolCallId);
    }

    public Map<String, String> approvedToolFingerprints() {
        return approvedToolFingerprints;
    }

    public boolean isApprovedToolCall(String toolCallId, String fingerprint) {
        if (toolCallId == null) {
            return false;
        }
        String boundFp = approvedToolFingerprints.get(toolCallId);
        if (boundFp != null) {
            return Objects.equals(boundFp, fingerprint);
        }
        return approvedToolCallIds.contains(toolCallId);
    }

    public void addPendingApproval(ToolApprovalRecord record) {
        if (record != null) {
            pendingApprovals.addIfAbsent(record);
        }
    }

    public List<ToolApprovalRecord> pendingApprovals() {
        return List.copyOf(pendingApprovals);
    }

    public void addDeniedReason(String reason) {
        if (hasText(reason)) {
            deniedReasons.add(reason.trim());
        }
    }

    public List<String> deniedReasons() {
        return List.copyOf(deniedReasons);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public static final class Scope implements AutoCloseable {
        private final HitlApprovalContext previous;

        private Scope(HitlApprovalContext previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static final class Builder {
        private String sessionId;
        private String runId;
        private String userId;
        private String employeeId;
        private boolean hitlEnabled = true;
        private final Set<String> interruptOnTools = new LinkedHashSet<>();
        private final Set<String> approvedToolCallIds = new LinkedHashSet<>();
        private final Map<String, String> approvedToolFingerprints = new LinkedHashMap<>();

        public Builder sessionId(String sessionId) {
            this.sessionId = sessionId;
            return this;
        }

        public Builder runId(String runId) {
            this.runId = runId;
            return this;
        }

        public Builder userId(String userId) {
            this.userId = userId;
            return this;
        }

        public Builder employeeId(String employeeId) {
            this.employeeId = employeeId;
            return this;
        }

        public Builder hitlEnabled(boolean hitlEnabled) {
            this.hitlEnabled = hitlEnabled;
            return this;
        }

        public Builder interruptOnTools(Collection<String> interruptOnTools) {
            this.interruptOnTools.clear();
            if (interruptOnTools != null) {
                for (String tool : interruptOnTools) {
                    if (hasText(tool)) {
                        this.interruptOnTools.add(tool.trim());
                    }
                }
            }
            return this;
        }

        public Builder approvedToolCallIds(Collection<String> approvedToolCallIds) {
            this.approvedToolCallIds.clear();
            if (approvedToolCallIds != null) {
                for (String id : approvedToolCallIds) {
                    if (hasText(id)) {
                        this.approvedToolCallIds.add(id.trim());
                    }
                }
            }
            return this;
        }

        public Builder approvedToolFingerprints(Map<String, String> fingerprints) {
            this.approvedToolFingerprints.clear();
            if (fingerprints != null) {
                fingerprints.forEach((id, fp) -> {
                    if (hasText(id) && hasText(fp)) {
                        String trimmedId = id.trim();
                        this.approvedToolFingerprints.put(trimmedId, fp.trim());
                        this.approvedToolCallIds.add(trimmedId);
                    }
                });
            }
            return this;
        }

        public HitlApprovalContext build() {
            return new HitlApprovalContext(this);
        }
    }
}
