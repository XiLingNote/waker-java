package com.waker.storage.dws;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Per-employee personal DingTalk (dws) auto-reply configuration.
 *
 * <p>{@code mode}: {@code draft} (generate reply and wait for the employee to confirm) or {@code auto}
 * (send immediately as the employee). {@code scope}: {@code direct}, {@code at_me}, or {@code both}.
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
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public static final String MODE_DRAFT = "draft";
    public static final String MODE_AUTO = "auto";
    public static final String SCOPE_DIRECT = "direct";
    public static final String SCOPE_AT_ME = "at_me";
    public static final String SCOPE_BOTH = "both";
    public static final int MAX_REPLIES_PER_HOUR_CAP = 120;
    public static final int MAX_CUSTOM_INSTRUCTIONS_CHARS = 2000;
    public static final int MAX_EXCLUDED_SENDERS = 100;

    private static final Set<String> MODES = Set.of(MODE_DRAFT, MODE_AUTO);
    private static final Set<String> SCOPES = Set.of(SCOPE_DIRECT, SCOPE_AT_ME, SCOPE_BOTH);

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
    }

    public static DwsAutoReplySettingsRecord defaults(String userId) {
        Instant now = Instant.now();
        return new DwsAutoReplySettingsRecord(
                userId, false, MODE_DRAFT, SCOPE_DIRECT, null, "", List.of(), 20, 60, 0L, now, now);
    }

    public boolean listensDirect() {
        return SCOPE_DIRECT.equals(scope) || SCOPE_BOTH.equals(scope);
    }

    public boolean listensAtMe() {
        return SCOPE_AT_ME.equals(scope) || SCOPE_BOTH.equals(scope);
    }

    public boolean autoSend() {
        return MODE_AUTO.equals(mode);
    }

    private static String normalize(String raw, Set<String> allowed, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return allowed.contains(v) ? v : fallback;
    }
}
