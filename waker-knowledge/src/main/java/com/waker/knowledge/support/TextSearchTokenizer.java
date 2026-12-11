package com.waker.knowledge.support;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared deterministic tokenizer producing lowercase word tokens and CJK character bigrams
 * for local project document and DeerMem relevance scoring.
 */
public final class TextSearchTokenizer {

    private static final Pattern TOKEN_PATTERN = Pattern.compile("[\\p{L}\\p{N}_-]+");

    private TextSearchTokenizer() {}

    public static List<String> tokenize(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        Set<String> tokens = new LinkedHashSet<>();
        Matcher matcher = TOKEN_PATTERN.matcher(lower);
        while (matcher.find()) {
            String token = matcher.group();
            if (token.length() >= 2) {
                tokens.add(token);
            }
            addCjkBigramsIfPresent(token, tokens);
        }
        return List.copyOf(tokens);
    }

    private static void addCjkBigramsIfPresent(String token, Set<String> target) {
        StringBuilder cjkRun = new StringBuilder();
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            if (Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN) {
                cjkRun.append(ch);
            } else {
                flushCjkBigrams(cjkRun, target);
            }
        }
        flushCjkBigrams(cjkRun, target);
    }

    private static void flushCjkBigrams(StringBuilder cjkRun, Set<String> target) {
        if (cjkRun.length() == 1) {
            target.add(cjkRun.toString());
        } else if (cjkRun.length() >= 2) {
            for (int i = 0; i < cjkRun.length() - 1; i++) {
                target.add(cjkRun.substring(i, i + 2));
            }
        }
        cjkRun.setLength(0);
    }
}
