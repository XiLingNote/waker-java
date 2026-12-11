package com.waker.runtime.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Recursively strips forbidden fields such as {@code reasoning_effort} from outbound OpenAI-compatible JSON payloads.
 * LiteLLM gateways may hang indefinitely when forwarding {@code reasoning_effort} to Gemini models.
 */
public final class LlmRequestBodySanitizer {

    private static final Logger log = LoggerFactory.getLogger(LlmRequestBodySanitizer.class);
    public static final String FORBIDDEN_FIELD = "reasoning_effort";

    private final ObjectMapper objectMapper;
    private final boolean stripReasoningEffort;

    public LlmRequestBodySanitizer(boolean stripReasoningEffort) {
        this(new ObjectMapper(), stripReasoningEffort);
    }

    public LlmRequestBodySanitizer(ObjectMapper objectMapper, boolean stripReasoningEffort) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.stripReasoningEffort = stripReasoningEffort;
    }

    public boolean isStripReasoningEffort() {
        return stripReasoningEffort;
    }

    public String sanitize(String body) {
        if (!stripReasoningEffort || body == null || body.isEmpty() || !body.contains(FORBIDDEN_FIELD)) {
            return body;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root != null && removeForbiddenField(root)) {
                String sanitized = objectMapper.writeValueAsString(root);
                log.debug("Stripped '{}' from outbound LLM request payload", FORBIDDEN_FIELD);
                return sanitized;
            }
            return body;
        } catch (Exception ex) {
            log.warn("Outbound LLM request body could not be parsed as JSON; leaving unchanged: {}", ex.getMessage());
            return body;
        }
    }

    public byte[] sanitize(byte[] body) {
        if (!stripReasoningEffort || body == null || body.length == 0) {
            return body;
        }
        String raw = new String(body, StandardCharsets.UTF_8);
        if (!raw.contains(FORBIDDEN_FIELD)) {
            return body;
        }
        String sanitized = sanitize(raw);
        if (Objects.equals(raw, sanitized)) {
            return body;
        }
        return sanitized.getBytes(StandardCharsets.UTF_8);
    }

    private boolean removeForbiddenField(JsonNode node) {
        boolean modified = false;
        if (node instanceof ObjectNode objectNode) {
            if (objectNode.remove(FORBIDDEN_FIELD) != null) {
                modified = true;
            }
            for (Map.Entry<String, JsonNode> entry : objectNode.properties()) {
                if (removeForbiddenField(entry.getValue())) {
                    modified = true;
                }
            }
        } else if (node instanceof ArrayNode arrayNode) {
            for (JsonNode item : arrayNode) {
                if (removeForbiddenField(item)) {
                    modified = true;
                }
            }
        }
        return modified;
    }
}
