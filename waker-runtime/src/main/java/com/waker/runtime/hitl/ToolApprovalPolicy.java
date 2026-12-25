package com.waker.runtime.hitl;

import com.waker.common.json.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Parameter-aware risk evaluation policy for high-risk tool calls.
 * Supports employee-level {@code interrupt_on} declarations, built-in critical/high/medium risk tool rules,
 * dangerous shell command inspection, and deterministic SHA-256 action fingerprinting.
 */
public final class ToolApprovalPolicy {

    public enum DecisionAction {
        ALLOW,
        ASK,
        DENY
    }

    public enum ApprovalMode {
        ASK,
        AUTO,
        FULL;

        public static ApprovalMode parse(Object raw) {
            if (raw == null) {
                return null;
            }
            String normalized = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "ask" -> ASK;
                case "auto" -> AUTO;
                case "full" -> FULL;
                default -> null;
            };
        }
    }

    public record Evaluation(
            DecisionAction action, String riskLevel, String source, String reason, String fingerprint) {}

    private static final Set<String> SHELL_TOOL_NAMES =
            Set.of("bash", "bash_exec", "shell", "shell_exec", "shell_execute", "run_command");

    private static final Set<String> HIGH_RISK_TOOLS = Set.of(
            "bash",
            "bash_exec",
            "shell",
            "shell_exec",
            "shell_execute",
            "run_command",
            "delete_file",
            "remove_file",
            "rm",
            "execute_sql",
            "drop_table");

    private static final Set<String> MEDIUM_RISK_TOOLS =
            Set.of("write_file", "edit_file", "patch_file", "memory_save", "memory_promote");

    private static final Set<String> FILESYSTEM_MUTATING_TOOLS =
            Set.of("write_file", "edit_file", "patch_file", "delete_file", "remove_file");

    private static final Set<String> WEB_TOOLS = Set.of("web_fetch", "web_search");

    private static final Set<String> MEMORY_WRITE_TOOLS = Set.of("memory_save", "memory_promote");

    private static final List<NamedPattern> CRITICAL_COMMAND_PATTERNS = List.of(
            new NamedPattern(
                    "rm_rf",
                    Pattern.compile(
                            "(?:^|[\\s;|&])rm\\s+(?:-[a-zA-Z]*r[a-zA-Z]*f|-[a-zA-Z]*f[a-zA-Z]*r|--recursive\\s+--force|--force\\s+--recursive)(?:\\s|$)",
                            Pattern.CASE_INSENSITIVE)),
            new NamedPattern("mkfs_format", Pattern.compile("\\bmkfs(?:\\.[a-z0-9]+)?\\b", Pattern.CASE_INSENSITIVE)),
            new NamedPattern(
                    "dd_block_device",
                    Pattern.compile("\\bdd\\s+.*\\bof=/dev/(?:sd|vd|nvme|hd)", Pattern.CASE_INSENSITIVE)),
            new NamedPattern("fork_bomb", Pattern.compile(":\\(\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:")),
            new NamedPattern(
                    "shutdown_reboot",
                    Pattern.compile("\\b(?:shutdown|reboot|poweroff|halt)\\b", Pattern.CASE_INSENSITIVE)),
            new NamedPattern(
                    "chmod_world_writable",
                    Pattern.compile("\\bchmod\\s+(?:-R\\s+)?(?:0?777|a\\+rwx)\\b", Pattern.CASE_INSENSITIVE)),
            new NamedPattern(
                    "remote_pipe_exec",
                    Pattern.compile(
                            "\\b(?:curl|wget)\\b[^|\\n]*\\|\\s*(?:sudo\\s+)?(?:ba)?sh\\b", Pattern.CASE_INSENSITIVE)),
            new NamedPattern(
                    "sensitive_host_file",
                    Pattern.compile(
                            "(?:/etc/(?:shadow|sudoers)|/proc/[^\\s/]+/environ|/var/run/docker\\.sock|(?:^|[\\s/\"'])\\.env(?:\\b|[\"']))",
                            Pattern.CASE_INSENSITIVE)));

    private static final Pattern SHELL_MUTATING_PATTERN = Pattern.compile(
            "\\b(?:rm|mv|chmod|chown|kill|pkill|curl|wget|ssh|scp|git\\s+push|docker\\s+rm|kubectl\\s+(?:delete|apply|rollout)|pip\\s+install)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern REDLINE_DESTRUCTIVE_PATTERN = Pattern.compile(
            "(?:^|[\\s;|&])rm\\s+(?:-[a-zA-Z]*r[a-zA-Z]*f|-[a-zA-Z]*f[a-zA-Z]*r)\\s+/(?:\\s|$|\\*)|\\bmkfs\\b|\\bdd\\s+.*\\bof=/dev/|:\\(\\)\\s*\\{",
            Pattern.CASE_INSENSITIVE);

    private final boolean denyCriticalRedline;

    public ToolApprovalPolicy() {
        this(false);
    }

    public ToolApprovalPolicy(boolean denyCriticalRedline) {
        this.denyCriticalRedline = denyCriticalRedline;
    }

    public static boolean isShellToolName(String toolName) {
        return toolName != null && SHELL_TOOL_NAMES.contains(normalize(toolName));
    }

    public Evaluation evaluate(
            String employeeId,
            String toolName,
            Map<String, Object> args,
            Collection<String> employeeInterruptOn,
            boolean hitlEnabled) {
        return evaluate(employeeId, toolName, args, employeeInterruptOn, hitlEnabled, null);
    }

    public Evaluation evaluate(
            String employeeId,
            String toolName,
            Map<String, Object> args,
            Collection<String> employeeInterruptOn,
            boolean hitlEnabled,
            ApprovalMode approvalMode) {
        String normalizedTool = normalize(toolName);
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        Set<String> normalizedInterruptOn = normalizeSet(employeeInterruptOn);
        String fingerprint = computeFingerprint(employeeId, normalizedTool, safeArgs);

        boolean hasInterruptRules = !normalizedInterruptOn.isEmpty();

        // Full approval mode skips per-run interactive approval prompts while still enforcing critical security
        // redlines
        // (and employee allowedTools / toolkit restrictions at agent construction time).
        if (approvalMode == ApprovalMode.FULL) {
            if (SHELL_TOOL_NAMES.contains(normalizedTool)) {
                String cmd = extractCommandString(safeArgs);
                if (REDLINE_DESTRUCTIVE_PATTERN.matcher(cmd).find()) {
                    return new Evaluation(
                            DecisionAction.DENY,
                            "critical",
                            "builtin_redline_deny",
                            "Command matched critical security redline even under full approval mode",
                            fingerprint);
                }
            }
            return new Evaluation(
                    DecisionAction.ALLOW,
                    "low",
                    "approval_mode_full",
                    "Skipped per-run approval interception under full approval mode",
                    fingerprint);
        }

        // Ask mode explicitly activates high/medium-risk tool interception even without an explicit
        // HitlApprovalContext.
        boolean effectiveHitlEnabled = hitlEnabled || approvalMode == ApprovalMode.ASK;
        if (approvalMode == null && !effectiveHitlEnabled && !hasInterruptRules) {
            return new Evaluation(
                    DecisionAction.ALLOW, "low", "hitl_disabled", "HITL protection is not active", fingerprint);
        }

        // 1. Inspect shell command arguments for critical destructive operations
        if (SHELL_TOOL_NAMES.contains(normalizedTool)) {
            String cmd = extractCommandString(safeArgs);
            for (NamedPattern critical : CRITICAL_COMMAND_PATTERNS) {
                if (critical.pattern().matcher(cmd).find()) {
                    if (denyCriticalRedline
                            && REDLINE_DESTRUCTIVE_PATTERN.matcher(cmd).find()) {
                        return new Evaluation(
                                DecisionAction.DENY,
                                "critical",
                                "builtin_deny:" + critical.name(),
                                "Command matched critical security redline (" + critical.name() + ")",
                                fingerprint);
                    }
                    return new Evaluation(
                            DecisionAction.ASK,
                            "critical",
                            "builtin_critical:" + critical.name(),
                            "Command matched critical destructive pattern (" + critical.name() + ")",
                            fingerprint);
                }
            }
            if ((effectiveHitlEnabled || hasInterruptRules || approvalMode == ApprovalMode.AUTO)
                    && SHELL_MUTATING_PATTERN.matcher(cmd).find()) {
                return new Evaluation(
                        DecisionAction.ASK,
                        "high",
                        "builtin_shell_mutating",
                        "Shell command contains mutating or external network operation",
                        fingerprint);
            }
            DwsCommandRiskClassifier.Classification dwsClass = DwsCommandRiskClassifier.classify(cmd);
            if (dwsClass == DwsCommandRiskClassifier.Classification.MUTATING) {
                return new Evaluation(
                        DecisionAction.ASK,
                        "high",
                        "builtin_dws_mutating",
                        "DingTalk CLI (dws) write or external operation requires human approval",
                        fingerprint);
            }
            if (dwsClass == DwsCommandRiskClassifier.Classification.READ_ONLY
                    && !normalizedInterruptOn.contains("dws:read")
                    && !normalizedInterruptOn.contains("*")
                    && !normalizedInterruptOn.contains("all")) {
                return new Evaluation(
                        DecisionAction.ALLOW,
                        "low",
                        "builtin_dws_readonly",
                        "Read-only DingTalk CLI (dws) query is allowed",
                        fingerprint);
            }
        }

        // Auto mode without explicit HITL run or employee interrupt_on rules allows non-critical standard tools.
        if (approvalMode == ApprovalMode.AUTO && !effectiveHitlEnabled && !hasInterruptRules) {
            return new Evaluation(
                    DecisionAction.ALLOW,
                    "low",
                    "approval_mode_auto_standard",
                    "Allowed under standard auto approval policy",
                    fingerprint);
        }

        // 2. Check employee-configured interrupt_on rules
        boolean matchedInterruptOn = matchesInterruptOn(normalizedTool, normalizedInterruptOn);

        // 3. Evaluate built-in high/medium risk tools when HITL is enabled or matched by interrupt_on
        if (HIGH_RISK_TOOLS.contains(normalizedTool)) {
            return new Evaluation(
                    DecisionAction.ASK,
                    "high",
                    matchedInterruptOn ? "employee_interrupt_on" : "builtin_high_risk_tool",
                    "High-risk tool requires human approval: " + toolName,
                    fingerprint);
        }

        if (MEDIUM_RISK_TOOLS.contains(normalizedTool)) {
            return new Evaluation(
                    DecisionAction.ASK,
                    "medium",
                    matchedInterruptOn ? "employee_interrupt_on" : "builtin_medium_risk_tool",
                    "Mutating tool requires human approval: " + toolName,
                    fingerprint);
        }

        if (matchedInterruptOn) {
            return new Evaluation(
                    DecisionAction.ASK,
                    "medium",
                    "employee_interrupt_on",
                    "Tool matched employee interrupt_on policy: " + toolName,
                    fingerprint);
        }

        return new Evaluation(
                DecisionAction.ALLOW, "low", "default_allow", "Tool is low-risk and allowed", fingerprint);
    }

    public static String computeFingerprint(String employeeId, String toolName, Map<String, Object> args) {
        Map<String, Object> canonicalPayload = new TreeMap<>();
        canonicalPayload.put("employee_id", employeeId == null ? "" : employeeId.trim());
        canonicalPayload.put("tool_name", toolName == null ? "" : toolName.trim());
        canonicalPayload.put("args", sortRecursively(args == null ? Map.of() : args));
        String json = JsonUtils.toJson(canonicalPayload);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 32);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static boolean matchesInterruptOn(String normalizedTool, Set<String> interruptOn) {
        if (interruptOn.isEmpty() || normalizedTool.isEmpty()) {
            return false;
        }
        for (String rule : interruptOn) {
            if ("*".equals(rule) || "all".equals(rule) || rule.equals(normalizedTool)) {
                return true;
            }
            if (("shell".equals(rule) || "bash".equals(rule)) && SHELL_TOOL_NAMES.contains(normalizedTool)) {
                return true;
            }
            if ("filesystem".equals(rule) && FILESYSTEM_MUTATING_TOOLS.contains(normalizedTool)) {
                return true;
            }
            if ("web".equals(rule) && WEB_TOOLS.contains(normalizedTool)) {
                return true;
            }
            if ("memory".equals(rule) && MEMORY_WRITE_TOOLS.contains(normalizedTool)) {
                return true;
            }
            if (rule.contains("*") && globMatches(rule, normalizedTool)) {
                return true;
            }
        }
        return false;
    }

    private static boolean globMatches(String pattern, String candidate) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else if ("\\.[]{}()+-^$|?".indexOf(c) >= 0) {
                regex.append('\\').append(c);
            } else {
                regex.append(c);
            }
        }
        regex.append('$');
        return Pattern.matches(regex.toString(), candidate);
    }

    private static String extractCommandString(Map<String, Object> args) {
        for (String key : List.of("command", "cmd", "script", "input")) {
            Object val = args.get(key);
            if (val != null && !String.valueOf(val).isBlank()) {
                return String.valueOf(val).trim();
            }
        }
        return JsonUtils.toJson(args);
    }

    private static Object sortRecursively(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    sorted.put(String.valueOf(entry.getKey()), sortRecursively(entry.getValue()));
                }
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(ToolApprovalPolicy::sortRecursively).toList();
        }
        return value;
    }

    private static Set<String> normalizeSet(Collection<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String val : values) {
            String normalized = normalize(val);
            if (!normalized.isEmpty()) {
                result.add(normalized);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private record NamedPattern(String name, Pattern pattern) {}
}
