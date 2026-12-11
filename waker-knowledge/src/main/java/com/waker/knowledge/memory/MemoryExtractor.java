package com.waker.knowledge.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.json.JsonUtils;
import com.waker.knowledge.rag.KnowledgeSourceFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;

/**
 * Extracts structured long-term memory candidate facts (category, confidence, half-life days,
 * and correction signal) from filtered conversation fragments, with optional LLM JSON repair retries
 * and deterministic rule-based extraction fallback.
 */
public final class MemoryExtractor {

    private static final Logger log = LoggerFactory.getLogger(MemoryExtractor.class);
    private static final int MAX_REPAIR_RETRIES = 2;
    public static final double DEFAULT_HALF_LIFE_DAYS = 30.0;

    public enum FactCategory {
        PREFERENCE(45.0),
        CONSTRAINT(60.0),
        CORRECTION(60.0),
        WORKFLOW(30.0),
        PROJECT_CONTEXT(30.0),
        IDENTITY(90.0),
        GENERAL(30.0);

        private final double defaultHalfLifeDays;

        FactCategory(double defaultHalfLifeDays) {
            this.defaultHalfLifeDays = defaultHalfLifeDays;
        }

        public double defaultHalfLifeDays() {
            return defaultHalfLifeDays;
        }

        public static FactCategory parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) {
                return GENERAL;
            }
            String normalized =
                    raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
            for (FactCategory category : values()) {
                if (category.name().equals(normalized)) {
                    return category;
                }
            }
            return switch (normalized) {
                case "PREF", "USER_PREFERENCE" -> PREFERENCE;
                case "RULE", "POLICY" -> CONSTRAINT;
                case "FIX", "FEEDBACK" -> CORRECTION;
                case "PROJECT", "CONTEXT" -> PROJECT_CONTEXT;
                case "PROFILE", "ROLE" -> IDENTITY;
                default -> GENERAL;
            };
        }
    }

    public record ExtractedFact(
            String fact, FactCategory category, double confidence, double halfLifeDays, double correctionBoost) {

        public ExtractedFact {
            fact = fact == null ? "" : fact.trim();
            category = category == null ? FactCategory.GENERAL : category;
            confidence = Math.max(0.1, Math.min(1.0, confidence));
            halfLifeDays = halfLifeDays <= 0.0 ? category.defaultHalfLifeDays() : halfLifeDays;
            correctionBoost = Math.max(0.0, correctionBoost);
        }
    }

    /**
     * Lightweight LLM extraction adapter avoiding hard coupling to specific LLM client modules.
     */
    @FunctionalInterface
    public interface FactExtractionModel {
        String complete(String systemPrompt, String userTranscript);
    }

    @Nullable
    private final FactExtractionModel extractionModel;

    private final double defaultHalfLifeDays;
    private final int maxMessageChars;

    public MemoryExtractor() {
        this(null, DEFAULT_HALF_LIFE_DAYS, MemoryMessageFilter.DEFAULT_MAX_MESSAGE_CHARS);
    }

    public MemoryExtractor(@Nullable FactExtractionModel extractionModel) {
        this(extractionModel, DEFAULT_HALF_LIFE_DAYS, MemoryMessageFilter.DEFAULT_MAX_MESSAGE_CHARS);
    }

    public MemoryExtractor(
            @Nullable FactExtractionModel extractionModel, double defaultHalfLifeDays, int maxMessageChars) {
        this.extractionModel = extractionModel;
        this.defaultHalfLifeDays = defaultHalfLifeDays > 0.0 ? defaultHalfLifeDays : DEFAULT_HALF_LIFE_DAYS;
        this.maxMessageChars = maxMessageChars > 0 ? maxMessageChars : MemoryMessageFilter.DEFAULT_MAX_MESSAGE_CHARS;
    }

    public List<ExtractedFact> extract(List<MemoryMessageFilter.MemoryMessage> rawMessages) {
        List<MemoryMessageFilter.MemoryMessage> filtered =
                MemoryMessageFilter.filterMessagesForMemory(rawMessages, maxMessageChars);
        if (filtered.isEmpty()) {
            return List.of();
        }
        if (extractionModel == null) {
            return extractByRules(filtered, defaultHalfLifeDays);
        }
        try {
            return extractWithModelAndRepair(filtered);
        } catch (Exception ex) {
            log.warn(
                    "Model memory extraction failed, falling back to deterministic rule extractor: {}",
                    ex.getMessage());
            return extractByRules(filtered, defaultHalfLifeDays);
        }
    }

    private List<ExtractedFact> extractWithModelAndRepair(List<MemoryMessageFilter.MemoryMessage> filtered) {
        StringBuilder transcript = new StringBuilder();
        double maxCorrectionBoost = 0.0;
        for (MemoryMessageFilter.MemoryMessage msg : filtered) {
            transcript.append(msg.role()).append(": ").append(msg.content()).append('\n');
            if ("user".equals(msg.role())) {
                maxCorrectionBoost =
                        Math.max(maxCorrectionBoost, MemoryMessageFilter.detectCorrectionBoost(msg.content()));
            }
        }

        String basePrompt =
                """
                Extract durable user preferences, constraints, corrections, workflows, and project facts as a JSON array:
                [{"fact": "...", "category": "PREFERENCE|CONSTRAINT|CORRECTION|WORKFLOW|PROJECT_CONTEXT|IDENTITY|GENERAL", "confidence": 0.85, "halfLifeDays": 30.0, "correctionBoost": 0.0}].
                Return [] if there are no durable facts. Output ONLY valid JSON.
                """;

        String currentInput = transcript.toString();
        for (int attempt = 0; attempt <= MAX_REPAIR_RETRIES; attempt++) {
            String raw = extractionModel.complete(basePrompt, currentInput);
            List<ExtractedFact> parsed = tryParseFacts(raw, maxCorrectionBoost);
            if (parsed != null) {
                return parsed;
            }
            currentInput = transcript
                    + "\nPrevious invalid output:\n"
                    + (raw == null ? "" : raw)
                    + "\nRepair instruction: Return ONLY a valid JSON array.";
        }

        log.warn("Exhausted JSON repair retries during memory extraction; falling back to rules");
        return extractByRules(filtered, defaultHalfLifeDays);
    }

    @Nullable
    private List<ExtractedFact> tryParseFacts(@Nullable String raw, double detectedCorrectionBoost) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = stripCodeFences(raw);
        try {
            List<RawFactItem> items = JsonUtils.mapper().readValue(cleaned, new TypeReference<>() {});
            if (items == null) {
                return List.of();
            }
            Map<String, ExtractedFact> deduped = new LinkedHashMap<>();
            for (RawFactItem item : items) {
                if (item == null || item.fact() == null || item.fact().isBlank()) {
                    continue;
                }
                if (MemoryMessageFilter.containsSensitiveSecret(item.fact())) {
                    continue;
                }
                FactCategory category = FactCategory.parse(item.category());
                double conf = item.confidence() == null ? 0.8 : item.confidence();
                double itemBoost = item.correctionBoost() == null ? 0.0 : item.correctionBoost();
                double effectiveBoost = Math.max(
                        itemBoost,
                        category == FactCategory.CORRECTION
                                ? Math.max(MemoryMessageFilter.DEFAULT_CORRECTION_BOOST, detectedCorrectionBoost)
                                : detectedCorrectionBoost);
                if (effectiveBoost > 0.0 && category == FactCategory.GENERAL) {
                    category = FactCategory.CORRECTION;
                }
                double halfLife = (item.halfLifeDays() != null && item.halfLifeDays() > 0.0)
                        ? item.halfLifeDays()
                        : Math.max(defaultHalfLifeDays, category.defaultHalfLifeDays());
                String safeFact =
                        KnowledgeSourceFormatter.truncateSafe(item.fact().trim(), 320, "...");
                deduped.putIfAbsent(
                        safeFact.toLowerCase(Locale.ROOT),
                        new ExtractedFact(safeFact, category, conf, halfLife, effectiveBoost));
            }
            return List.copyOf(deduped.values());
        } catch (Exception ex) {
            return null;
        }
    }

    public static List<ExtractedFact> extractByRules(List<MemoryMessageFilter.MemoryMessage> filtered) {
        return extractByRules(filtered, DEFAULT_HALF_LIFE_DAYS);
    }

    public static List<ExtractedFact> extractByRules(
            List<MemoryMessageFilter.MemoryMessage> filtered, double defaultHalfLifeDays) {
        if (filtered == null || filtered.isEmpty()) {
            return List.of();
        }
        double baseHalfLife = defaultHalfLifeDays > 0.0 ? defaultHalfLifeDays : DEFAULT_HALF_LIFE_DAYS;
        Map<String, ExtractedFact> facts = new LinkedHashMap<>();

        for (MemoryMessageFilter.MemoryMessage msg : filtered) {
            if (!"user".equals(msg.role())) {
                continue;
            }
            String text = msg.content().trim();
            if (text.isEmpty() || MemoryMessageFilter.containsSensitiveSecret(text)) {
                continue;
            }
            double boost = MemoryMessageFilter.detectCorrectionBoost(text);
            FactCategory category = classifyByRules(text, boost);
            if (category == null) {
                continue;
            }
            double confidence =
                    switch (category) {
                        case CORRECTION -> 0.90;
                        case CONSTRAINT -> 0.85;
                        case IDENTITY -> 0.85;
                        case PREFERENCE, PROJECT_CONTEXT, WORKFLOW -> 0.80;
                        case GENERAL -> 0.70;
                    };
            double halfLife = Math.max(baseHalfLife, category.defaultHalfLifeDays());
            String compact = KnowledgeSourceFormatter.truncateSafe(text, 240, "...");
            facts.putIfAbsent(
                    compact.toLowerCase(Locale.ROOT),
                    new ExtractedFact(compact, category, confidence, halfLife, boost));
        }
        return List.copyOf(facts.values());
    }

    @Nullable
    private static FactCategory classifyByRules(String text, double correctionBoost) {
        if (correctionBoost > 0.0) {
            return FactCategory.CORRECTION;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (containsAny(lower, "必须", "禁止", "严禁", "规范", "约定", "always ", "must ", "never ", "rule", "convention")) {
            return FactCategory.CONSTRAINT;
        }
        if (containsAny(lower, "偏好", "喜欢", "习惯", "prefer", "favorite", "like to", "style")) {
            return FactCategory.PREFERENCE;
        }
        if (containsAny(lower, "本项目", "项目采用", "项目使用", "技术栈", "architecture", "tech stack", "we use", "our project")) {
            return FactCategory.PROJECT_CONTEXT;
        }
        if (containsAny(lower, "工作流", "流程", "步骤", "workflow", "pipeline", "deploy")) {
            return FactCategory.WORKFLOW;
        }
        if (containsAny(lower, "我是", "我负责", "担任", "i am ", "my role")) {
            return FactCategory.IDENTITY;
        }
        return null;
    }

    private static boolean containsAny(String lower, String... keywords) {
        for (String kw : keywords) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static String stripCodeFences(String raw) {
        String s = raw.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline > 0) {
                s = s.substring(firstNewline + 1);
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
        }
        return s.trim();
    }

    private record RawFactItem(
            String fact, String category, Double confidence, Double halfLifeDays, Double correctionBoost) {}
}
