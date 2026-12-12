package com.waker.runtime.hitl;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Classifies shell invocations targeting the DingTalk Workspace CLI ({@code dws}) into
 * {@link Classification#READ_ONLY}, {@link Classification#MUTATING}, or {@link Classification#NOT_DWS}.
 *
 * <p>Security posture is fail-closed: any chained/piped/redirected shell expression mentioning {@code dws},
 * any {@code --yes}/{@code -y} flag, any write/external verb, or any unrecognized {@code dws} subcommand is
 * classified as {@link Classification#MUTATING} so HITL human approval is enforced.
 */
public final class DwsCommandRiskClassifier {

    public enum Classification {
        NOT_DWS,
        READ_ONLY,
        MUTATING
    }

    private static final Pattern DWS_TOKEN_PATTERN =
            Pattern.compile("(^|[\\s;|&()\"'`])(?:\\S*/)?dws(?:\\s|$)", Pattern.CASE_INSENSITIVE);

    private static final Pattern SHELL_METACHAR_PATTERN = Pattern.compile("[;&|`<>\\n\\r]|\\$\\(");

    private static final Set<String> SAFE_TOP_LEVEL_SUBCOMMANDS = Set.of("schema", "version", "help");

    private static final Set<String> READ_ONLY_VERBS = Set.of(
            "list",
            "ls",
            "get",
            "info",
            "search",
            "find",
            "query",
            "show",
            "view",
            "read",
            "status",
            "check",
            "explain",
            "describe",
            "inspect",
            "count",
            "stats",
            "summary",
            "detail",
            "details",
            "members",
            "tree",
            "diff",
            "cat",
            "preview",
            "validate");

    private static final Set<String> MUTATING_VERBS = Set.of(
            "send",
            "create",
            "add",
            "new",
            "update",
            "edit",
            "patch",
            "set",
            "delete",
            "del",
            "remove",
            "rm",
            "reply",
            "forward",
            "approve",
            "reject",
            "cancel",
            "revoke",
            "transfer",
            "move",
            "mv",
            "copy",
            "cp",
            "upload",
            "export",
            "import",
            "login",
            "logout",
            "reset",
            "install",
            "uninstall",
            "publish",
            "unpublish",
            "archive",
            "restore",
            "complete",
            "finish",
            "close",
            "start",
            "stop",
            "trigger",
            "call",
            "write",
            "append",
            "insert",
            "upsert",
            "sync",
            "push",
            "post",
            "put",
            "grant",
            "share",
            "kick",
            "mute",
            "unmute",
            "pin",
            "unpin");

    private DwsCommandRiskClassifier() {}

    public static Classification classify(String rawCommand) {
        if (rawCommand == null || rawCommand.isBlank()) {
            return Classification.NOT_DWS;
        }
        String trimmed = rawCommand.trim();
        if (!DWS_TOKEN_PATTERN.matcher(trimmed).find()) {
            return Classification.NOT_DWS;
        }

        // Any shell chaining, piping, redirection, or command substitution involving dws is treated as
        // mutating/high-risk.
        if (SHELL_METACHAR_PATTERN.matcher(trimmed).find()) {
            return Classification.MUTATING;
        }

        List<String> tokens = tokenize(trimmed);
        if (tokens.isEmpty() || !isDwsBinary(tokens.get(0))) {
            return Classification.MUTATING;
        }

        List<String> positional = new ArrayList<>();
        boolean hasHelpOrVersion = false;
        boolean hasDryRun = false;
        boolean hasYes = false;

        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            String lower = token.toLowerCase(Locale.ROOT);
            if ("--help".equals(lower) || "-h".equals(lower) || "--version".equals(lower) || "-v".equals(token)) {
                hasHelpOrVersion = true;
                continue;
            }
            if ("--dry-run".equals(lower)) {
                hasDryRun = true;
                continue;
            }
            if ("--yes".equals(lower) || "-y".equals(lower)) {
                hasYes = true;
                continue;
            }
            if (token.startsWith("-")) {
                // Skip flag value if flag takes a separate argument (not --flag=val)
                if (!token.contains("=")
                        && i + 1 < tokens.size()
                        && !tokens.get(i + 1).startsWith("-")) {
                    // Boolean flags like --compact/--all/--verbose/--debug/--intl/--device don't consume the next
                    // positional
                    if (!isKnownBooleanFlag(lower)) {
                        i++;
                    }
                }
                continue;
            }
            positional.add(lower);
        }

        if (hasYes) {
            return Classification.MUTATING;
        }
        if (hasHelpOrVersion || hasDryRun) {
            return Classification.READ_ONLY;
        }
        if (positional.isEmpty()) {
            return Classification.READ_ONLY;
        }
        if (SAFE_TOP_LEVEL_SUBCOMMANDS.contains(positional.get(0))) {
            return Classification.READ_ONLY;
        }

        boolean matchedReadVerb = false;
        for (String arg : positional) {
            String normalized = arg.startsWith("+") ? arg.substring(1) : arg;
            String[] segments = normalized.split("[-_:/]+");
            for (String segment : segments) {
                if (MUTATING_VERBS.contains(segment)) {
                    return Classification.MUTATING;
                }
                if (READ_ONLY_VERBS.contains(segment)) {
                    matchedReadVerb = true;
                }
            }
        }

        return matchedReadVerb ? Classification.READ_ONLY : Classification.MUTATING;
    }

    private static boolean isDwsBinary(String firstToken) {
        if (firstToken == null || firstToken.isBlank()) {
            return false;
        }
        String normalized = firstToken.trim();
        if ("dws".equalsIgnoreCase(normalized)) {
            return true;
        }
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 && "dws".equalsIgnoreCase(normalized.substring(slash + 1));
    }

    private static boolean isKnownBooleanFlag(String lowerFlag) {
        return Set.of(
                        "--compact",
                        "--all",
                        "--verbose",
                        "--debug",
                        "--mock",
                        "--intl",
                        "--device",
                        "--recommend",
                        "--no-proxy",
                        "--effective")
                .contains(lowerFlag);
    }

    private static List<String> tokenize(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;

        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && !inSingle) {
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                continue;
            }
            if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(c);
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }
}
