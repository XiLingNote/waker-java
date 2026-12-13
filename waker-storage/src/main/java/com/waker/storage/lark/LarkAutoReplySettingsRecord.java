package com.waker.storage.lark;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Per-employee personal Feishu/Lark ({@code lark-cli}) auto-reply configuration.
 *
 * <p>{@code mode}: {@code draft_approval} (generate reply draft and wait for human approval),
 * {@code whitelist_auto} (auto-reply when matching {@code allowedChatIds} or {@code allowedSenderIds},
 * otherwise save as draft), or {@code full_auto} (reply immediately as the employee).
 */
public record LarkAutoReplySettingsRecord(
        String userId,
        boolean enabled,
        String mode,
        String employeeId,
        String watchChatIds,
        int pollIntervalSeconds,
        String allowedChatIds,
        String allowedSenderIds,
        List<String> excludedSenders,
        String customPrompt,
        String replySuffix,
        int maxDailyReplies,
        int conversationCooldownSeconds,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public static final String MODE_DRAFT_APPROVAL = "draft_approval";
    public static final String MODE_WHITELIST_AUTO = "whitelist_auto";
    public static final String MODE_FULL_AUTO = "full_auto";

    public static final int MIN_POLL_INTERVAL_SECONDS = 5;
    public static final int DEFAULT_POLL_INTERVAL_SECONDS = 20;
    public static final int MAX_POLL_INTERVAL_SECONDS = 3600;

    public static final int DEFAULT_MAX_DAILY_REPLIES = 50;
    public static final int MAX_DAILY_REPLIES_CAP = 1000;
    public static final int MAX_CUSTOM_PROMPT_CHARS = 2000;
    public static final int MAX_REPLY_SUFFIX_CHARS = 120;
    public static final int MAX_EXCLUDED_SENDERS = 100;

    private static final Set<String> MODES = Set.of(MODE_DRAFT_APPROVAL, MODE_WHITELIST_AUTO, MODE_FULL_AUTO);

    public LarkAutoReplySettingsRecord {
        mode = normalizeMode(mode);
        employeeId = (employeeId == null || employeeId.isBlank()) ? null : employeeId.trim();
        watchChatIds = normalizeCsv(watchChatIds);
        pollIntervalSeconds = pollIntervalSeconds <= 0
                ? DEFAULT_POLL_INTERVAL_SECONDS
                : Math.max(MIN_POLL_INTERVAL_SECONDS, Math.min(pollIntervalSeconds, MAX_POLL_INTERVAL_SECONDS));
        allowedChatIds = normalizeCsv(allowedChatIds);
        allowedSenderIds = normalizeCsv(allowedSenderIds);
        excludedSenders = excludedSenders == null
                ? List.of()
                : excludedSenders.stream()
                        .filter(s -> s != null && !s.isBlank())
                        .map(String::trim)
                        .distinct()
                        .limit(MAX_EXCLUDED_SENDERS)
                        .toList();
        customPrompt = customPrompt == null ? "" : customPrompt.trim();
        if (customPrompt.length() > MAX_CUSTOM_PROMPT_CHARS) {
            customPrompt = customPrompt.substring(0, MAX_CUSTOM_PROMPT_CHARS);
        }
        replySuffix = replySuffix == null ? "" : replySuffix.trim();
        if (replySuffix.length() > MAX_REPLY_SUFFIX_CHARS) {
            replySuffix = replySuffix.substring(0, MAX_REPLY_SUFFIX_CHARS);
        }
        maxDailyReplies = Math.max(
                1, Math.min(maxDailyReplies <= 0 ? DEFAULT_MAX_DAILY_REPLIES : maxDailyReplies, MAX_DAILY_REPLIES_CAP));
        conversationCooldownSeconds = Math.max(0, Math.min(conversationCooldownSeconds, 3600));
    }

    public static LarkAutoReplySettingsRecord defaults(String userId) {
        Instant now = Instant.now();
        return new LarkAutoReplySettingsRecord(
                userId,
                false,
                MODE_DRAFT_APPROVAL,
                null,
                "",
                DEFAULT_POLL_INTERVAL_SECONDS,
                "",
                "",
                List.of(),
                "",
                "",
                DEFAULT_MAX_DAILY_REPLIES,
                30,
                0L,
                now,
                now);
    }

    public List<String> watchChatIdList() {
        return splitCsv(watchChatIds);
    }

    public List<String> allowedChatIdList() {
        return splitCsv(allowedChatIds);
    }

    public List<String> allowedSenderIdList() {
        return splitCsv(allowedSenderIds);
    }

    public boolean isDraftApproval() {
        return MODE_DRAFT_APPROVAL.equals(mode);
    }

    public boolean isWhitelistAuto() {
        return MODE_WHITELIST_AUTO.equals(mode);
    }

    public boolean isFullAuto() {
        return MODE_FULL_AUTO.equals(mode);
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return MODE_DRAFT_APPROVAL;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if ("draft".equals(v)) {
            return MODE_DRAFT_APPROVAL;
        }
        if ("auto".equals(v)) {
            return MODE_FULL_AUTO;
        }
        return MODES.contains(v) ? v : MODE_DRAFT_APPROVAL;
    }

    private static String normalizeCsv(String raw) {
        List<String> items = splitCsv(raw);
        return String.join(",", items);
    }

    public static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split("[,;\\n\\r]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }
}
