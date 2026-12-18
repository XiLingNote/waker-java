package com.waker.storage.dws;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Per-employee personal DingTalk (dws) auto-reply configuration.
 *
 * <p>{@code mode}: {@code draft} (generate reply and wait for the employee to confirm), {@code auto}
 * (send immediately as the employee), or {@code forward} (analyze incoming messages and forward valuable insights
 * via private DM to {@code forwardToUser} without replying in the source chat).
 * {@code scope}: {@code direct}, {@code at_me}, {@code both}, or {@code group} (monitor specified {@code watchChatIds}).
 */
public record DwsAutoReplySettingsRecord(
        String userId,
        boolean enabled,
        String mode,
        String scope,
        String employeeId,
        String customInstructions,
        List<String> excludedSenders,
        int maxRepliesPerHour,
        int conversationCooldownSeconds,
        String watchChatIds,
        String forwardToUser,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public static final String MODE_DRAFT = "draft";
    public static final String MODE_AUTO = "auto";
    public static final String MODE_FORWARD = "forward";
    public static final String MODE_OK_FORWARD = "ok_forward";
    public static final String SCOPE_DIRECT = "direct";
    public static final String SCOPE_AT_ME = "at_me";
    public static final String SCOPE_BOTH = "both";
    public static final String SCOPE_GROUP = "group";
    public static final int MAX_REPLIES_PER_HOUR_CAP = 120;
    public static final int MAX_CUSTOM_INSTRUCTIONS_CHARS = 2000;
    public static final int MAX_EXCLUDED_SENDERS = 100;
    public static final int MAX_FORWARD_TO_USER_CHARS = 160;

    private static final Set<String> MODES = Set.of(MODE_DRAFT, MODE_AUTO, MODE_FORWARD, MODE_OK_FORWARD);
    private static final Set<String> SCOPES = Set.of(SCOPE_DIRECT, SCOPE_AT_ME, SCOPE_BOTH, SCOPE_GROUP);

    public DwsAutoReplySettingsRecord {
        mode = normalize(mode, MODES, MODE_DRAFT);
        scope = normalize(scope, SCOPES, SCOPE_DIRECT);
        employeeId = (employeeId == null || employeeId.isBlank()) ? null : employeeId.trim();
        customInstructions = customInstructions == null ? "" : customInstructions.trim();
        if (customInstructions.length() > MAX_CUSTOM_INSTRUCTIONS_CHARS) {
            customInstructions = customInstructions.substring(0, MAX_CUSTOM_INSTRUCTIONS_CHARS);
        }
        excludedSenders = excludedSenders == null
                ? List.of()
                : excludedSenders.stream()
                        .filter(s -> s != null && !s.isBlank())
                        .map(String::trim)
                        .distinct()
                        .limit(MAX_EXCLUDED_SENDERS)
                        .toList();
        maxRepliesPerHour =
                Math.max(1, Math.min(maxRepliesPerHour <= 0 ? 20 : maxRepliesPerHour, MAX_REPLIES_PER_HOUR_CAP));
        conversationCooldownSeconds = Math.max(0, Math.min(conversationCooldownSeconds, 3600));
        watchChatIds = normalizeCsv(watchChatIds);
        forwardToUser = forwardToUser == null ? "" : forwardToUser.trim();
        if (forwardToUser.length() > MAX_FORWARD_TO_USER_CHARS) {
            forwardToUser = forwardToUser.substring(0, MAX_FORWARD_TO_USER_CHARS);
        }
    }

    /** Backward-compatible constructor for callers/tests omitting {@code watchChatIds} and {@code forwardToUser}. */
    public DwsAutoReplySettingsRecord(
            String userId,
            boolean enabled,
            String mode,
            String scope,
            String employeeId,
            String customInstructions,
            List<String> excludedSenders,
            int maxRepliesPerHour,
            int conversationCooldownSeconds,
            long version,
            Instant createdAt,
            Instant updatedAt) {
        this(
                userId,
                enabled,
                mode,
                scope,
                employeeId,
                customInstructions,
                excludedSenders,
                maxRepliesPerHour,
                conversationCooldownSeconds,
                "",
                "",
                version,
                createdAt,
                updatedAt);
    }

    public static DwsAutoReplySettingsRecord defaults(String userId) {
        Instant now = Instant.now();
        return new DwsAutoReplySettingsRecord(
                userId, false, MODE_DRAFT, SCOPE_DIRECT, null, "", List.of(), 20, 60, "", "", 0L, now, now);
    }

    public boolean listensDirect() {
        return SCOPE_DIRECT.equals(scope) || SCOPE_BOTH.equals(scope);
    }

    public boolean listensAtMe() {
        return SCOPE_AT_ME.equals(scope) || SCOPE_BOTH.equals(scope);
    }

    public boolean listensGroup() {
        return SCOPE_GROUP.equals(scope);
    }

    public List<String> watchChatIdList() {
        if (watchChatIds == null || watchChatIds.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(watchChatIds.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    public boolean autoSend() {
        return MODE_AUTO.equals(mode);
    }

    public boolean isForwardMode() {
        return MODE_FORWARD.equals(mode) || MODE_OK_FORWARD.equals(mode);
    }

    public boolean isOkForwardMode() {
        return MODE_OK_FORWARD.equals(mode);
    }

    private static String normalizeCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return java.util.Arrays.stream(raw.split("[,\\n\\r]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .collect(java.util.stream.Collectors.joining(","));
    }

    private static String normalize(String raw, Set<String> allowed, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return allowed.contains(v) ? v : fallback;
    }
}
