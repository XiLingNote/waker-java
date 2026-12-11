package com.waker.knowledge.memory;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Filters conversation messages before long-term memory extraction, removing system/tool chatter,
 * empty greetings/fillers, oversized tool logs/stacktraces, and sensitive credentials/secrets.
 */
public final class MemoryMessageFilter {

    public static final int DEFAULT_MAX_MESSAGE_CHARS = 4000;
    public static final double DEFAULT_CORRECTION_BOOST = 0.35;

    private static final Set<String> GREETING_OR_FILLER_PHRASES = Set.of(
            "hi",
            "hello",
            "hey",
            "yo",
            "ok",
            "okay",
            "k",
            "thanks",
            "thank you",
            "thx",
            "ty",
            "bye",
            "goodbye",
            "good",
            "great",
            "nice",
            "cool",
            "sure",
            "yes",
            "no",
            "yep",
            "nope",
            "got it",
            "understood",
            "sounds good",
            "alright",
            "ping",
            "test",
            "你好",
            "您好",
            "哈喽",
            "在吗",
            "谢谢",
            "多谢",
            "感谢",
            "好的",
            "好吧",
            "行",
            "可以",
            "收到",
            "明白",
            "知道了",
            "了解",
            "嗯",
            "嗯嗯",
            "哦",
            "哈哈",
            "呵呵",
            "再见",
            "拜拜",
            "早安",
            "晚安",
            "已记住",
            "没问题",
            "不用谢",
            "不客气",
            "明白了",
            "记住了",
            "测试");

    private static final List<String> CORRECTION_MARKERS = List.of(
            "不对",
            "错了",
            "纠正",
            "更正",
            "其实是",
            "不是这样",
            "实际上",
            "不要再",
            "别再",
            "以后请",
            "改用",
            "记住",
            "actually,",
            "actually ",
            "correction:",
            "no, ",
            "instead,",
            "please remember",
            "don't do",
            "do not ",
            "stop using",
            "never use");

    private static final Pattern STACK_FRAME_PATTERN = Pattern.compile("(?m)^\\s*at\\s+[\\w.$]+\\([^)]*\\)");
    private static final Pattern LOG_LINE_PATTERN = Pattern.compile(
            "(?m)^(?:\\d{4}-\\d{2}-\\d{2}[T\\s]\\d{2}:\\d{2}:\\d{2}|\\[(?:INFO|DEBUG|WARN|ERROR|TRACE)\\])");
    private static final Pattern PRIVATE_KEY_PATTERN = Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern TOKEN_PREFIX_PATTERN = Pattern.compile(
            "\\b(?:sk-(?:live-|proj-|test-)?[A-Za-z0-9_-]{8,}|pk-(?:live-|test-)?[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{12,}|gho_[A-Za-z0-9]{12,}|glpat-[A-Za-z0-9_-]{12,}|xox[baprs]-[A-Za-z0-9-]{10,}|wkp_[A-Za-z0-9_-]{8,}|AIza[0-9A-Za-z_-]{16,}|AKIA[0-9A-Z]{12,})");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9\\-._~+/]{8,}=*");
    private static final Pattern KV_CREDENTIAL_PATTERN = Pattern.compile(
            "(?i)\\b(?:api_?key|access_?token|refresh_?token|auth_?token|secret_?key|client_?secret|password|passwd|private_?key|jwt_?secret|token)\\s*[:=]\\s*['\"]?([A-Za-z0-9\\-._~+/!@#$%^&*]{6,})['\"]?");
    private static final Pattern CONNECTION_URL_PASSWORD_PATTERN =
            Pattern.compile("(?i)(?:jdbc:)?[a-z]+://[^\\s/:]+:[^\\s/@]+@[^\\s]+");

    private MemoryMessageFilter() {}

    /**
     * Lightweight conversation message view used by DeerMem extraction and filtering.
     */
    public record MemoryMessage(String role, String content, Map<String, Object> metadata) {

        public MemoryMessage {
            role = role == null ? "" : role.trim().toLowerCase(Locale.ROOT);
            content = content == null ? "" : content;
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        public static MemoryMessage user(String content) {
            return new MemoryMessage("user", content, Map.of());
        }

        public static MemoryMessage assistant(String content) {
            return new MemoryMessage("assistant", content, Map.of());
        }

        public static MemoryMessage system(String content) {
            return new MemoryMessage("system", content, Map.of());
        }

        public static MemoryMessage tool(String content) {
            return new MemoryMessage("tool", content, Map.of());
        }
    }

    public static List<MemoryMessage> filterMessagesForMemory(List<MemoryMessage> messages) {
        return filterMessagesForMemory(messages, DEFAULT_MAX_MESSAGE_CHARS);
    }

    public static List<MemoryMessage> filterMessagesForMemory(List<MemoryMessage> messages, int maxMessageChars) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        int charLimit = maxMessageChars > 0 ? maxMessageChars : DEFAULT_MAX_MESSAGE_CHARS;
        return messages.stream()
                .filter(msg -> msg != null && ("user".equals(msg.role()) || "assistant".equals(msg.role())))
                .filter(msg -> !isMetadataMarkedHidden(msg.metadata()))
                .filter(msg -> msg.content() != null && !msg.content().isBlank())
                .filter(msg -> !isHiddenContent(msg.content()))
                .filter(msg -> !isGreetingOrEmptyFiller(msg.content()))
                .filter(msg -> !isOversizedOrToolLog(msg.content(), charLimit))
                .filter(msg -> !containsSensitiveSecret(msg.content()))
                .toList();
    }

    public static double detectCorrectionBoost(String content) {
        if (content == null || content.isBlank()) {
            return 0.0;
        }
        String lower = content.trim().toLowerCase(Locale.ROOT);
        for (String marker : CORRECTION_MARKERS) {
            if (lower.contains(marker)) {
                return DEFAULT_CORRECTION_BOOST;
            }
        }
        return 0.0;
    }

    public static boolean isGreetingOrEmptyFiller(String content) {
        if (content == null || content.isBlank()) {
            return true;
        }
        String stripped = content.trim()
                .replaceAll("[\\p{Punct}\\p{IsPunctuation}\\s]+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
        if (stripped.isEmpty()) {
            return true;
        }
        if (GREETING_OR_FILLER_PHRASES.contains(stripped)) {
            return true;
        }
        String[] parts = stripped.split("\\s+");
        if (parts.length > 1 && stripped.length() <= 24) {
            boolean allFillers = true;
            for (String part : parts) {
                if (!GREETING_OR_FILLER_PHRASES.contains(part)) {
                    allFillers = false;
                    break;
                }
            }
            if (allFillers) {
                return true;
            }
        }
        // Very short single-token noise without CJK semantic intent
        if (stripped.length() <= 3 && !containsHanCharacter(stripped)) {
            return true;
        }
        return false;
    }

    public static boolean isOversizedOrToolLog(String content, int maxMessageChars) {
        if (content == null) {
            return false;
        }
        if (content.length() > maxMessageChars) {
            return true;
        }
        if (content.contains("Traceback (most recent call last):") || content.contains("Exception in thread ")) {
            return true;
        }
        if (countMatches(STACK_FRAME_PATTERN, content) >= 4) {
            return true;
        }
        if (countMatches(LOG_LINE_PATTERN, content) >= 5) {
            return true;
        }
        return false;
    }

    public static boolean containsSensitiveSecret(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        return PRIVATE_KEY_PATTERN.matcher(content).find()
                || TOKEN_PREFIX_PATTERN.matcher(content).find()
                || BEARER_PATTERN.matcher(content).find()
                || KV_CREDENTIAL_PATTERN.matcher(content).find()
                || CONNECTION_URL_PASSWORD_PATTERN.matcher(content).find();
    }

    private static boolean isMetadataMarkedHidden(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return false;
        }
        return Boolean.TRUE.equals(metadata.get("hidden"))
                || Boolean.TRUE.equals(metadata.get("internal"))
                || Boolean.TRUE.equals(metadata.get("skip_memory"));
    }

    private static boolean isHiddenContent(String content) {
        String trimmed = content.trim();
        return trimmed.startsWith("[HIDDEN]")
                || trimmed.startsWith("[COMPACTED_SUMMARY]")
                || trimmed.startsWith("<system>")
                || trimmed.startsWith("<context>")
                || trimmed.startsWith("<tool_output>");
    }

    private static boolean containsHanCharacter(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }

    private static int countMatches(Pattern pattern, String content) {
        Matcher matcher = pattern.matcher(content);
        int count = 0;
        while (matcher.find()) {
            count++;
            if (count >= 5) {
                return count;
            }
        }
        return count;
    }
}
