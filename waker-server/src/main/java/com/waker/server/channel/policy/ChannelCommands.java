package com.waker.server.channel.policy;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared IM command parser and proactive briefing reference marker extractor.
 */
public final class ChannelCommands {

    public static final Set<String> KNOWN_COMMANDS = Set.of(
            "/agent",
            "/bootstrap",
            "/goal",
            "/new",
            "/status",
            "/models",
            "/model",
            "/memory",
            "/employees",
            "/employee",
            "/approvals",
            "/approve",
            "/reject",
            "/help");

    private static final Pattern DIGEST_MARKER_PATTERN = Pattern.compile("\\[digest:([A-Za-z0-9._-]+)]");
    private static final Pattern SESSION_MARKER_PATTERN = Pattern.compile("\\[session:([A-Za-z0-9._:-]+)]");

    private ChannelCommands() {}

    public static String stripLeadingMentions(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String remainder = text;
        while (!remainder.isEmpty()) {
            if (Character.isWhitespace(remainder.charAt(0))) {
                break;
            }
            int splitIdx = findFirstWhitespace(remainder);
            String firstToken = splitIdx < 0 ? remainder : remainder.substring(0, splitIdx);
            if (!isLeadingMentionToken(firstToken)) {
                break;
            }
            if (splitIdx < 0) {
                return "";
            }
            remainder = remainder.substring(splitIdx).stripLeading();
        }
        return remainder;
    }

    public static Optional<String> extractConnectCode(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String[] parts = text.trim().split("\\s+");
        int index = 0;
        while (index < parts.length && isLeadingMentionToken(parts[index])) {
            index++;
        }
        if (index + 1 >= parts.length) {
            return Optional.empty();
        }
        if ("/connect".equalsIgnoreCase(parts[index])) {
            return Optional.of(parts[index + 1].trim());
        }
        return Optional.empty();
    }

    public static boolean isKnownCommand(String text) {
        if (text == null || !text.startsWith("/")) {
            return false;
        }
        int splitIdx = findFirstWhitespace(text);
        String cmd = (splitIdx < 0 ? text : text.substring(0, splitIdx)).toLowerCase(Locale.ROOT);
        return KNOWN_COMMANDS.contains(cmd);
    }

    public static String commandName(String text) {
        if (text == null || !text.startsWith("/")) {
            return "";
        }
        int splitIdx = findFirstWhitespace(text);
        return (splitIdx < 0 ? text : text.substring(0, splitIdx)).toLowerCase(Locale.ROOT);
    }

    public static String commandArgument(String text) {
        if (text == null || !text.startsWith("/")) {
            return "";
        }
        int splitIdx = findFirstWhitespace(text);
        if (splitIdx < 0 || splitIdx + 1 >= text.length()) {
            return "";
        }
        return text.substring(splitIdx + 1).trim();
    }

    public static Optional<String> extractDigestMarker(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = DIGEST_MARKER_PATTERN.matcher(text);
        return matcher.find() ? Optional.of(matcher.group(1).trim()) : Optional.empty();
    }

    public static Optional<String> extractSessionMarker(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = SESSION_MARKER_PATTERN.matcher(text);
        return matcher.find() ? Optional.of(matcher.group(1).trim()) : Optional.empty();
    }

    public static boolean isLeadingMentionToken(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        if (token.startsWith("<@") && token.endsWith(">") && token.length() > 3) {
            return true;
        }
        return token.startsWith("@") && token.length() > 1;
    }

    private static int findFirstWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return i;
            }
        }
        return -1;
    }
}
