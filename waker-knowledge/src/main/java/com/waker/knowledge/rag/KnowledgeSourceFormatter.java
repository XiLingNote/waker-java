package com.waker.knowledge.rag;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.lang.Nullable;

/**
 * Layer 4: Sanitizes knowledge titles, source URIs/paths, and excerpts (masking internal paths,
 * private IPs, emails, tokens, and credentials) and enforces per-hit & total context character/UTF-8 budgets.
 */
public final class KnowledgeSourceFormatter {

    public static final int DEFAULT_MAX_CHARS_PER_HIT = 800;
    public static final int DEFAULT_MAX_TOTAL_CHARS = 8000;
    public static final int DEFAULT_MAX_SNIPPET_CHARS = 240;

    private static final String TRUNCATED_SUFFIX = "...[truncated]";
    private static final String ELLIPSIS = "...";

    private static final Pattern PRIVATE_KEY_PATTERN =
            Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern URL_USERINFO_PATTERN =
            Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://)([^\\s/@:]+:[^\\s/@]+)@");
    private static final Pattern URL_QUERY_SECRET_PATTERN = Pattern.compile(
            "(?i)([?&](?:api_?key|token|access_token|refresh_token|secret|password|passwd|auth|signature|sig)=)([^&\\s#]+)");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9\\-._~+/]+=*");
    private static final Pattern KNOWN_TOKEN_PATTERN = Pattern.compile(
            "\\b(?:sk-(?:live-|proj-|test-)?[A-Za-z0-9_-]{8,}|pk-(?:live-|test-)?[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{12,}|gho_[A-Za-z0-9]{12,}|glpat-[A-Za-z0-9_-]{12,}|xox[baprs]-[A-Za-z0-9-]{10,}|wkp_[A-Za-z0-9_-]{8,}|AIza[0-9A-Za-z_-]{16,}|AKIA[0-9A-Z]{12,})");
    private static final Pattern KV_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b(api_?key|access_?token|refresh_?token|auth_?token|secret_?key|client_?secret|password|passwd|private_?key|jwt_?secret|token)\\s*([:=])\\s*(['\"]?)([^\\s'\",;}\\]]{4,})\\3");
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");
    private static final Pattern PRIVATE_IP_PATTERN = Pattern.compile(
            "(?<![0-9.])(?:10\\.(?:\\d{1,3}\\.){2}\\d{1,3}|172\\.(?:1[6-9]|2\\d|3[01])\\.\\d{1,3}\\.\\d{1,3}|192\\.168\\.\\d{1,3}\\.\\d{1,3}|127\\.0\\.0\\.1|169\\.254\\.\\d{1,3}\\.\\d{1,3})(?::\\d{1,5})?(?![0-9.])");
    private static final Pattern FILE_URI_PATTERN = Pattern.compile("file://[^\\s\"'<>]+");
    private static final Pattern UNIX_HOST_PATH_PATTERN = Pattern.compile(
            "(?:^|(?<=[\\s\"'(=,:]))(?:/(?:Users|home|root|etc|var|opt|private|tmp|mnt|srv)/[^\\s\"'<>]+)");
    private static final Pattern WINDOWS_HOST_PATH_PATTERN =
            Pattern.compile("(?:^|(?<=[\\s\"'(=,:]))(?:[A-Za-z]:\\\\[^\\s\"'<>]+)");

    private final int maxCharsPerHit;
    private final int maxTotalChars;
    private final int maxSnippetChars;
    private final List<String> defaultSecretsToRedact;

    public KnowledgeSourceFormatter() {
        this(DEFAULT_MAX_CHARS_PER_HIT, DEFAULT_MAX_TOTAL_CHARS, DEFAULT_MAX_SNIPPET_CHARS, List.of());
    }

    public KnowledgeSourceFormatter(
            int maxCharsPerHit, int maxTotalChars, int maxSnippetChars, Collection<String> defaultSecretsToRedact) {
        this.maxCharsPerHit = maxCharsPerHit > 0 ? maxCharsPerHit : DEFAULT_MAX_CHARS_PER_HIT;
        this.maxTotalChars = maxTotalChars > 0 ? maxTotalChars : DEFAULT_MAX_TOTAL_CHARS;
        this.maxSnippetChars = maxSnippetChars > 0 ? maxSnippetChars : DEFAULT_MAX_SNIPPET_CHARS;
        this.defaultSecretsToRedact = sanitizeSecretList(defaultSecretsToRedact);
    }

    public record FormattedKnowledge(
            List<KnowledgeContracts.RetrievalHit> sanitizedHits,
            String llmText,
            List<KnowledgeContracts.KnowledgeSource> sourceArtifact,
            boolean truncated) {

        public FormattedKnowledge {
            sanitizedHits = sanitizedHits == null ? List.of() : List.copyOf(sanitizedHits);
            llmText = llmText == null ? "" : llmText;
            sourceArtifact = sourceArtifact == null ? List.of() : List.copyOf(sourceArtifact);
        }
    }

    public FormattedKnowledge format(List<KnowledgeContracts.RetrievalHit> hits) {
        return format(hits, maxCharsPerHit, maxTotalChars, maxSnippetChars, defaultSecretsToRedact);
    }

    public FormattedKnowledge format(List<KnowledgeContracts.RetrievalHit> hits, Collection<String> additionalSecrets) {
        List<String> combinedSecrets = new ArrayList<>(defaultSecretsToRedact);
        combinedSecrets.addAll(sanitizeSecretList(additionalSecrets));
        return format(hits, maxCharsPerHit, maxTotalChars, maxSnippetChars, combinedSecrets);
    }

    public static FormattedKnowledge format(
            List<KnowledgeContracts.RetrievalHit> hits,
            int maxCharsPerHit,
            int maxTotalChars,
            Collection<String> secretsToRedact) {
        return format(hits, maxCharsPerHit, maxTotalChars, DEFAULT_MAX_SNIPPET_CHARS, secretsToRedact);
    }

    public static FormattedKnowledge format(
            List<KnowledgeContracts.RetrievalHit> hits,
            int maxCharsPerHit,
            int maxTotalChars,
            int maxSnippetChars,
            Collection<String> secretsToRedact) {
        if (hits == null || hits.isEmpty()) {
            return new FormattedKnowledge(List.of(), "No relevant knowledge found.", List.of(), false);
        }
        int perHit = maxCharsPerHit <= 0 ? DEFAULT_MAX_CHARS_PER_HIT : maxCharsPerHit;
        int totalBudget = maxTotalChars <= 0 ? DEFAULT_MAX_TOTAL_CHARS : maxTotalChars;
        int snippetLimit = maxSnippetChars <= 0 ? DEFAULT_MAX_SNIPPET_CHARS : maxSnippetChars;
        List<String> secrets = sanitizeSecretList(secretsToRedact);

        StringBuilder llmText = new StringBuilder();
        List<KnowledgeContracts.RetrievalHit> sanitizedHits = new ArrayList<>();
        List<KnowledgeContracts.KnowledgeSource> sources = new ArrayList<>();
        boolean truncated = false;

        for (int i = 0; i < hits.size(); i++) {
            KnowledgeContracts.RetrievalHit hit = hits.get(i);
            if (hit == null) {
                continue;
            }
            int citationNumber = sources.size() + 1;
            String citation = "[" + citationNumber + "]";

            String safeTitle =
                    sanitizeText(hit.title() == null || hit.title().isBlank() ? "Untitled" : hit.title(), secrets);
            String safeUri = sanitizeText(hit.sourceUri(), secrets);
            String safeContent = sanitizeText(hit.content(), secrets);

            String boundedContent = safeContent;
            if (safeContent.length() > perHit) {
                boundedContent = truncateSafe(safeContent, perHit, ELLIPSIS);
                truncated = true;
            }

            String header =
                    safeUri.isBlank() ? citation + " " + safeTitle : citation + " " + safeTitle + " (" + safeUri + ")";
            String entry = header + "\n" + boundedContent + "\n\n";

            if (llmText.length() + entry.length() > totalBudget) {
                int remaining = totalBudget - llmText.length();
                if (remaining > 32) {
                    String partial = truncateSafe(entry, remaining, TRUNCATED_SUFFIX);
                    llmText.append(partial);
                    String partialSnippet = truncateSafe(boundedContent, Math.min(snippetLimit, remaining), ELLIPSIS);
                    sanitizedHits.add(copyWithSanitizedFields(hit, safeTitle, safeUri, boundedContent));
                    sources.add(new KnowledgeContracts.KnowledgeSource(
                            citation,
                            hit.providerType(),
                            hit.providerName(),
                            hit.corpusId(),
                            hit.documentId(),
                            safeTitle,
                            safeUri.isBlank() ? null : safeUri,
                            hit.score(),
                            partialSnippet));
                }
                truncated = true;
                break;
            }

            llmText.append(entry);
            String snippet = truncateSafe(boundedContent, snippetLimit, ELLIPSIS);
            sanitizedHits.add(copyWithSanitizedFields(hit, safeTitle, safeUri, boundedContent));
            sources.add(new KnowledgeContracts.KnowledgeSource(
                    citation,
                    hit.providerType(),
                    hit.providerName(),
                    hit.corpusId(),
                    hit.documentId(),
                    safeTitle,
                    safeUri.isBlank() ? null : safeUri,
                    hit.score(),
                    snippet));
        }

        String finalLlmText = llmText.toString().trim();
        if (finalLlmText.length() > totalBudget) {
            finalLlmText = truncateSafe(finalLlmText, totalBudget, TRUNCATED_SUFFIX);
            truncated = true;
        }
        return new FormattedKnowledge(
                List.copyOf(sanitizedHits),
                finalLlmText.isEmpty() ? "No relevant knowledge found." : finalLlmText,
                List.copyOf(sources),
                truncated);
    }

    /**
     * Masks explicit secrets, tokens, credentials, emails, private IPs, and host filesystem paths.
     */
    public static String sanitizeText(String raw, Collection<String> secretsToRedact) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String sanitized = raw;
        if (secretsToRedact != null) {
            for (String secret : secretsToRedact) {
                if (secret != null && secret.length() >= 4) {
                    sanitized = sanitized.replace(secret, "[REDACTED]");
                }
            }
        }
        sanitized = PRIVATE_KEY_PATTERN.matcher(sanitized).replaceAll("[REDACTED_PRIVATE_KEY]");
        sanitized = URL_USERINFO_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]@");
        sanitized = URL_QUERY_SECRET_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("$1 [REDACTED]");
        sanitized = KNOWN_TOKEN_PATTERN.matcher(sanitized).replaceAll("[REDACTED]");
        sanitized = KV_SECRET_PATTERN.matcher(sanitized).replaceAll("$1$2$3[REDACTED]$3");
        sanitized = EMAIL_PATTERN.matcher(sanitized).replaceAll("[REDACTED_EMAIL]");
        sanitized = FILE_URI_PATTERN.matcher(sanitized).replaceAll("[REDACTED_PATH]");
        sanitized = UNIX_HOST_PATH_PATTERN.matcher(sanitized).replaceAll("[REDACTED_PATH]");
        sanitized = WINDOWS_HOST_PATH_PATTERN.matcher(sanitized).replaceAll("[REDACTED_PATH]");
        sanitized = PRIVATE_IP_PATTERN.matcher(sanitized).replaceAll("[REDACTED_IP]");
        return sanitized;
    }

    /**
     * Character-bounded truncation respecting UTF-16 surrogate pair boundaries so emoji/supplementary code points
     * are never split into unpaired surrogates.
     */
    public static String truncateSafe(String text, int maxChars, String suffix) {
        if (text == null || text.isEmpty() || maxChars <= 0) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        String effectiveSuffix = suffix == null ? "" : suffix;
        if (maxChars <= effectiveSuffix.length()) {
            return substringRespectingSurrogateBoundary(text, maxChars);
        }
        int contentLimit = maxChars - effectiveSuffix.length();
        return substringRespectingSurrogateBoundary(text, contentLimit) + effectiveSuffix;
    }

    /**
     * UTF-8 byte-bounded truncation respecting both multi-byte UTF-8 sequences and UTF-16 surrogate boundaries.
     */
    public static String truncateUtf8BytesSafe(String text, int maxBytes, String suffix) {
        if (text == null || text.isEmpty() || maxBytes <= 0) {
            return "";
        }
        byte[] fullBytes = text.getBytes(StandardCharsets.UTF_8);
        if (fullBytes.length <= maxBytes) {
            return text;
        }
        String effectiveSuffix = suffix == null ? "" : suffix;
        byte[] suffixBytes = effectiveSuffix.getBytes(StandardCharsets.UTF_8);
        if (maxBytes <= suffixBytes.length) {
            return prefixWithinUtf8Bytes(text, maxBytes);
        }
        return prefixWithinUtf8Bytes(text, maxBytes - suffixBytes.length) + effectiveSuffix;
    }

    /**
     * Merges and deduplicates sources from parent and sub-agent executions with clean re-indexing.
     */
    public static List<KnowledgeContracts.KnowledgeSource> forwardSources(
            List<KnowledgeContracts.KnowledgeSource> parentSources,
            List<KnowledgeContracts.KnowledgeSource> subAgentSources) {
        Map<String, KnowledgeContracts.KnowledgeSource> merged = new LinkedHashMap<>();
        addSources(merged, parentSources);
        addSources(merged, subAgentSources);

        List<KnowledgeContracts.KnowledgeSource> reindexed = new ArrayList<>(merged.size());
        int idx = 1;
        for (KnowledgeContracts.KnowledgeSource src : merged.values()) {
            reindexed.add(new KnowledgeContracts.KnowledgeSource(
                    "[" + (idx++) + "]",
                    src.providerType(),
                    src.providerName(),
                    src.corpusId(),
                    src.documentId(),
                    src.title(),
                    src.sourceUri(),
                    src.score(),
                    src.snippet()));
        }
        return List.copyOf(reindexed);
    }

    private static KnowledgeContracts.RetrievalHit copyWithSanitizedFields(
            KnowledgeContracts.RetrievalHit hit, String safeTitle, String safeUri, String boundedContent) {
        return new KnowledgeContracts.RetrievalHit(
                hit.sourceId(),
                hit.providerType(),
                hit.providerName(),
                hit.corpusId(),
                hit.documentId(),
                safeTitle,
                safeUri.isBlank() ? null : safeUri,
                boundedContent,
                hit.score(),
                hit.metadata());
    }

    private static String substringRespectingSurrogateBoundary(String text, int maxCodeUnits) {
        if (maxCodeUnits <= 0 || text.isEmpty()) {
            return "";
        }
        int end = Math.min(text.length(), maxCodeUnits);
        if (end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    private static String prefixWithinUtf8Bytes(String text, int maxBytes) {
        if (maxBytes <= 0 || text.isEmpty()) {
            return "";
        }
        int usedBytes = 0;
        int endIndex = 0;
        while (endIndex < text.length()) {
            int codePoint = text.codePointAt(endIndex);
            int charCount = Character.charCount(codePoint);
            int cpBytes = utf8Length(codePoint);
            if (usedBytes + cpBytes > maxBytes) {
                break;
            }
            usedBytes += cpBytes;
            endIndex += charCount;
        }
        return text.substring(0, endIndex);
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }

    private static List<String> sanitizeSecretList(@Nullable Collection<String> secrets) {
        if (secrets == null || secrets.isEmpty()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (String s : secrets) {
            if (s != null && s.length() >= 4) {
                list.add(s);
            }
        }
        return List.copyOf(list);
    }

    private static void addSources(
            Map<String, KnowledgeContracts.KnowledgeSource> target, List<KnowledgeContracts.KnowledgeSource> incoming) {
        if (incoming == null) {
            return;
        }
        for (KnowledgeContracts.KnowledgeSource src : incoming) {
            if (src == null) {
                continue;
            }
            String key = (src.providerName() == null ? "" : src.providerName())
                    + "::"
                    + (src.corpusId() == null ? "" : src.corpusId())
                    + "::"
                    + (src.documentId() == null ? "" : src.documentId())
                    + "::"
                    + (src.title() == null ? "" : src.title());
            target.putIfAbsent(key, src);
        }
    }
}
