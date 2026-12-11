package com.waker.server.channel.policy;

import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Resolves {@code @employee} mentions in IM messages (supporting {@code @employeeId}, {@code @Employee Name},
 * unique name prefixes, and skipping known bot aliases such as {@code @bot} / {@code @waker}).
 */
public final class EmployeeMentionResolver {

    public static final Set<String> DEFAULT_BOT_ALIASES =
            Set.of("bot", "waker", "wakerbot", "waker-bot", "deerbot", "robot", "ai", "assistant");

    public enum Status {
        NO_MENTION,
        MATCHED,
        DISABLED_EMPLOYEE,
        UNKNOWN_EMPLOYEE
    }

    public record Resolution(
            Status status,
            DigitalEmployeeProfile employee,
            String targetMention,
            String remainingText,
            boolean explicitEmployeeMention) {

        public static Resolution noMention(String remainingText) {
            return new Resolution(Status.NO_MENTION, null, null, remainingText == null ? "" : remainingText, false);
        }

        public static Resolution matched(DigitalEmployeeProfile employee, String targetMention, String remainingText) {
            return new Resolution(
                    Status.MATCHED, employee, targetMention, remainingText == null ? "" : remainingText, true);
        }

        public static Resolution disabled(DigitalEmployeeProfile employee, String targetMention, String remainingText) {
            return new Resolution(
                    Status.DISABLED_EMPLOYEE,
                    employee,
                    targetMention,
                    remainingText == null ? "" : remainingText,
                    true);
        }

        public static Resolution unknown(String targetMention, String remainingText) {
            return new Resolution(
                    Status.UNKNOWN_EMPLOYEE, null, targetMention, remainingText == null ? "" : remainingText, true);
        }
    }

    private EmployeeMentionResolver() {}

    public static Resolution resolve(
            String rawText, DigitalEmployeeRegistry registry, Set<String> configuredBotAliases) {
        if (rawText == null || rawText.isBlank()) {
            return Resolution.noMention("");
        }
        Objects.requireNonNull(registry, "registry must not be null");
        Set<String> botAliases = normalizeAliases(configuredBotAliases);
        List<DigitalEmployeeProfile> allEmployees = registry.findAll().stream()
                .sorted(Comparator.comparingInt((DigitalEmployeeProfile p) ->
                                Math.max(p.name().length(), p.employeeId().length()))
                        .reversed())
                .toList();

        String working = rawText.stripLeading();
        while (!working.isEmpty()) {
            if (working.startsWith("<@")) {
                int closeIdx = working.indexOf('>');
                if (closeIdx <= 2) {
                    break;
                }
                String inner = working.substring(2, closeIdx).trim();
                String rest = stripPostMentionSeparator(working.substring(closeIdx + 1));
                DigitalEmployeeProfile matchedById = findExactById(allEmployees, inner);
                if (matchedById != null) {
                    return matchedById.enabled()
                            ? Resolution.matched(matchedById, inner, rest)
                            : Resolution.disabled(matchedById, inner, rest);
                }
                working = rest;
                continue;
            }
            if (!working.startsWith("@") || working.length() == 1) {
                break;
            }
            String afterAt = working.substring(1);
            String firstToken = extractLeadingToken(afterAt);
            if (firstToken.isEmpty()) {
                break;
            }

            // 1. Exact ID or multi-word Name match (longest first)
            EmployeeMatch exactOrNameMatch = findEmployeeMatch(afterAt, allEmployees, botAliases);
            if (exactOrNameMatch != null) {
                String rest = stripPostMentionSeparator(afterAt.substring(exactOrNameMatch.matchedLength()));
                DigitalEmployeeProfile emp = exactOrNameMatch.profile();
                return emp.enabled()
                        ? Resolution.matched(emp, exactOrNameMatch.matchedText(), rest)
                        : Resolution.disabled(emp, exactOrNameMatch.matchedText(), rest);
            }

            // 2. Bot alias -> skip and inspect remaining text
            if (botAliases.contains(firstToken.toLowerCase(Locale.ROOT))) {
                working = stripPostMentionSeparator(afterAt.substring(firstToken.length()));
                continue;
            }

            // 3. Explicit unknown @target at leading mention position
            String rest = stripPostMentionSeparator(afterAt.substring(firstToken.length()));
            return Resolution.unknown(firstToken, rest);
        }

        // Fallback: check inline @employee mention preceded by whitespace (e.g. "请 @ops-oncall 排查")
        InlineMatch inline = findInlineEmployeeMention(working, allEmployees, botAliases);
        if (inline != null) {
            String cleaned = (working.substring(0, inline.atIndex()).stripTrailing()
                            + " "
                            + stripPostMentionSeparator(working.substring(
                                    inline.atIndex() + 1 + inline.match().matchedLength())))
                    .trim();
            DigitalEmployeeProfile emp = inline.match().profile();
            return emp.enabled()
                    ? Resolution.matched(emp, inline.match().matchedText(), cleaned)
                    : Resolution.disabled(emp, inline.match().matchedText(), cleaned);
        }

        return Resolution.noMention(working.trim());
    }

    private static EmployeeMatch findEmployeeMatch(
            String afterAt, List<DigitalEmployeeProfile> employees, Set<String> botAliases) {
        String firstToken = extractLeadingToken(afterAt);
        boolean firstTokenIsBotAlias = botAliases.contains(firstToken.toLowerCase(Locale.ROOT));

        // Pass 1: exact employeeId match (case-insensitive)
        for (DigitalEmployeeProfile emp : employees) {
            if (matchesAtStart(afterAt, emp.employeeId())) {
                return new EmployeeMatch(
                        emp,
                        emp.employeeId().length(),
                        afterAt.substring(0, emp.employeeId().length()));
            }
        }
        // Pass 2: exact employee name match (case-insensitive, supports spaces like "Ops On-Call")
        for (DigitalEmployeeProfile emp : employees) {
            if (matchesAtStart(afterAt, emp.name())) {
                return new EmployeeMatch(
                        emp,
                        emp.name().length(),
                        afterAt.substring(0, emp.name().length()));
            }
        }
        if (firstTokenIsBotAlias || firstToken.length() < 2) {
            return null;
        }
        // Pass 3: unique prefix match on firstToken against enabled employees' ID or name
        String lowerToken = firstToken.toLowerCase(Locale.ROOT);
        List<DigitalEmployeeProfile> prefixMatches = employees.stream()
                .filter(DigitalEmployeeProfile::enabled)
                .filter(emp -> emp.employeeId().toLowerCase(Locale.ROOT).startsWith(lowerToken)
                        || emp.name().toLowerCase(Locale.ROOT).startsWith(lowerToken))
                .toList();
        if (prefixMatches.size() == 1) {
            return new EmployeeMatch(prefixMatches.get(0), firstToken.length(), firstToken);
        }
        return null;
    }

    private static InlineMatch findInlineEmployeeMention(
            String text, List<DigitalEmployeeProfile> employees, Set<String> botAliases) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != '@') {
                continue;
            }
            if (i > 0 && !Character.isWhitespace(text.charAt(i - 1))) {
                continue;
            }
            String afterAt = text.substring(i + 1);
            if (afterAt.isEmpty()) {
                continue;
            }
            EmployeeMatch match = findEmployeeMatch(afterAt, employees, botAliases);
            if (match != null) {
                return new InlineMatch(i, match);
            }
        }
        return null;
    }

    private static DigitalEmployeeProfile findExactById(List<DigitalEmployeeProfile> employees, String candidateId) {
        for (DigitalEmployeeProfile emp : employees) {
            if (emp.employeeId().equalsIgnoreCase(candidateId)) {
                return emp;
            }
        }
        return null;
    }

    private static boolean matchesAtStart(String source, String target) {
        if (target == null || target.isEmpty() || source.length() < target.length()) {
            return false;
        }
        if (!source.regionMatches(true, 0, target, 0, target.length())) {
            return false;
        }
        if (source.length() == target.length()) {
            return true;
        }
        return isMentionBoundary(source.charAt(target.length()));
    }

    private static String extractLeadingToken(String afterAt) {
        int end = 0;
        while (end < afterAt.length() && !isMentionBoundary(afterAt.charAt(end))) {
            end++;
        }
        return afterAt.substring(0, end);
    }

    private static boolean isMentionBoundary(char ch) {
        return Character.isWhitespace(ch) || ch == ':' || ch == '：' || ch == ',' || ch == '，' || ch == ')' || ch == '）';
    }

    private static String stripPostMentionSeparator(String tail) {
        if (tail == null || tail.isEmpty()) {
            return "";
        }
        int idx = 0;
        while (idx < tail.length()) {
            char ch = tail.charAt(idx);
            if (ch == ':' || ch == '：' || ch == ',' || ch == '，' || Character.isWhitespace(ch)) {
                idx++;
            } else {
                break;
            }
        }
        return tail.substring(idx);
    }

    private static Set<String> normalizeAliases(Set<String> configured) {
        if (configured == null || configured.isEmpty()) {
            return DEFAULT_BOT_ALIASES;
        }
        java.util.Set<String> merged = new java.util.LinkedHashSet<>(DEFAULT_BOT_ALIASES);
        for (String alias : configured) {
            if (alias != null && !alias.isBlank()) {
                merged.add(alias.trim().toLowerCase(Locale.ROOT));
            }
        }
        return Set.copyOf(merged);
    }

    private record EmployeeMatch(DigitalEmployeeProfile profile, int matchedLength, String matchedText) {}

    private record InlineMatch(int atIndex, EmployeeMatch match) {}
}
