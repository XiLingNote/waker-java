package com.waker.runtime.team;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.json.JsonUtils;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Resilient parser for peer review JSON responses, tolerating {@code <think>} reasoning blocks
 * and Markdown code fences while defaulting malformed outputs to {@link PeerReviewVerdict#CHANGES_REQUESTED}.
 */
public final class PeerReviewResponseParser {

    private static final Pattern THINK_BLOCK_PATTERN = Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern CODE_FENCE_PATTERN = Pattern.compile("(?is)^```(?:json)?\\s*(.*?)\\s*```$");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private PeerReviewResponseParser() {}

    public static PeerReviewResult parse(String rawText, String reviewerEmployeeId, String reviewSessionId, int round) {
        Instant now = Instant.now();
        if (rawText == null || rawText.isBlank()) {
            return fallback(reviewerEmployeeId, reviewSessionId, round, now, "Empty review response");
        }

        String cleaned = THINK_BLOCK_PATTERN.matcher(rawText).replaceAll("").trim();
        var fenceMatcher = CODE_FENCE_PATTERN.matcher(cleaned);
        if (fenceMatcher.matches()) {
            cleaned = fenceMatcher.group(1).trim();
        }

        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start >= 0 && end > start) {
            String candidateJson = cleaned.substring(start, end + 1);
            try {
                Map<String, Object> map = JsonUtils.fromJson(candidateJson, MAP_TYPE);
                PeerReviewVerdict verdict = resolveVerdict(map);
                if (verdict != null) {
                    int score = resolveScore(map.get("score"), verdict);
                    List<String> issues = resolveIssues(map);
                    String comment = resolveComment(map);
                    return new PeerReviewResult(
                            verdict, score, issues, comment, reviewerEmployeeId, reviewSessionId, round, now);
                }
            } catch (Exception ignored) {
                // Fall through to safe non-approved fallback
            }
        }

        return fallback(
                reviewerEmployeeId,
                reviewSessionId,
                round,
                now,
                "Peer reviewer output did not contain a valid JSON verdict");
    }

    private static PeerReviewVerdict resolveVerdict(Map<String, Object> map) {
        if (map == null) {
            return null;
        }
        Object rawVerdict = map.get("verdict");
        if (rawVerdict != null) {
            String normalized = String.valueOf(rawVerdict).trim().toUpperCase(Locale.ROOT);
            switch (normalized) {
                case "APPROVED", "APPROVE", "PASS", "PASSED" -> {
                    return PeerReviewVerdict.APPROVED;
                }
                case "CHANGES_REQUESTED", "REVISE", "NEEDS_REVISION" -> {
                    return PeerReviewVerdict.CHANGES_REQUESTED;
                }
                case "REJECTED", "REJECT", "FAIL", "FAILED" -> {
                    return PeerReviewVerdict.REJECTED;
                }
                default -> {
                    // Fall through to check approved boolean
                }
            }
        }
        Object approvedObj = map.get("approved");
        if (approvedObj instanceof Boolean b) {
            return b ? PeerReviewVerdict.APPROVED : PeerReviewVerdict.CHANGES_REQUESTED;
        }
        return null;
    }

    private static int resolveScore(Object rawScore, PeerReviewVerdict verdict) {
        if (rawScore instanceof Number n) {
            return Math.max(0, Math.min(100, (int) Math.round(n.doubleValue())));
        }
        if (rawScore instanceof String s && !s.isBlank()) {
            try {
                return Math.max(0, Math.min(100, Integer.parseInt(s.trim())));
            } catch (NumberFormatException ignored) {
                // Use verdict default
            }
        }
        return switch (verdict) {
            case APPROVED -> 90;
            case CHANGES_REQUESTED -> 60;
            case REJECTED -> 30;
        };
    }

    private static List<String> resolveIssues(Map<String, Object> map) {
        List<String> issues = new ArrayList<>();
        Object rawIssues = map.get("issues");
        if (rawIssues instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    issues.add(String.valueOf(item).trim());
                }
            }
        }
        if (issues.isEmpty()) {
            Object guidance = map.get("revision_guidance");
            if (guidance != null && !String.valueOf(guidance).isBlank()) {
                issues.add(String.valueOf(guidance).trim());
            }
        }
        return List.copyOf(issues);
    }

    private static String resolveComment(Map<String, Object> map) {
        for (String key : List.of("comment", "summary", "reason")) {
            Object val = map.get(key);
            if (val != null && !String.valueOf(val).isBlank()) {
                String text = String.valueOf(val).trim().replaceAll("\\s+", " ");
                return text.length() <= 600 ? text : text.substring(0, 600);
            }
        }
        return "";
    }

    private static PeerReviewResult fallback(
            String reviewerEmployeeId, String reviewSessionId, int round, Instant now, String reason) {
        return new PeerReviewResult(
                PeerReviewVerdict.CHANGES_REQUESTED,
                40,
                List.of(reason),
                reason,
                reviewerEmployeeId,
                reviewSessionId,
                round,
                now);
    }
}
