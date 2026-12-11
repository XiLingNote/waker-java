package com.waker.server.polish;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.server.workspace.WorkspaceStorageProperties;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Refines user draft prompts via {@link WakerLlmModelFactory} with deterministic fallback when LLM is unavailable.
 */
@Service
public final class InputPolishService {

    private static final Logger log = LoggerFactory.getLogger(InputPolishService.class);
    private static final Duration POLISH_TIMEOUT = Duration.ofSeconds(15);

    private final WorkspaceStorageProperties workspaceProps;
    private final WakerRuntimeProperties runtimeProps;
    private final WakerLlmModelFactory modelFactory;

    @Autowired
    public InputPolishService(
            WorkspaceStorageProperties workspaceProps,
            WakerRuntimeProperties runtimeProps,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider) {
        this(workspaceProps, runtimeProps, modelFactoryProvider == null ? null : modelFactoryProvider.getIfAvailable());
    }

    public InputPolishService(
            WorkspaceStorageProperties workspaceProps,
            WakerRuntimeProperties runtimeProps,
            WakerLlmModelFactory modelFactory) {
        this.workspaceProps = workspaceProps == null ? WorkspaceStorageProperties.defaults() : workspaceProps;
        this.runtimeProps = Objects.requireNonNull(runtimeProps, "runtimeProps must not be null");
        this.modelFactory = modelFactory;
    }

    public PolishResult polish(String text, String context, String language, String modelName) {
        if (!workspaceProps.isInputPolishEnabled()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Input polish feature is disabled");
        }
        if (text == null || text.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "text must not be blank");
        }
        String trimmed = text.trim();
        if (trimmed.length() > workspaceProps.inputPolishMaxChars()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "text exceeds maximum allowed length of " + workspaceProps.inputPolishMaxChars() + " characters");
        }

        String targetModel =
                (modelName == null || modelName.isBlank()) ? runtimeProps.defaultModel() : modelName.trim();
        if (modelFactory != null) {
            try {
                Model model = modelFactory.createModel(targetModel);
                List<Msg> messages = buildMessages(trimmed, context, language);
                GenerateOptions options = GenerateOptions.builder()
                        .temperature(0.2)
                        .maxTokens(1024)
                        .build();
                List<ChatResponse> chunks = model.stream(messages, List.of(), options)
                        .contextWrite(LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.FOREGROUND))
                        .collectList()
                        .block(POLISH_TIMEOUT);
                String polished = extractText(chunks).trim();
                if (!polished.isEmpty()) {
                    return new PolishResult(trimmed, polished, !polished.equals(trimmed), targetModel, false);
                }
            } catch (Exception ex) {
                log.warn("Input polish LLM call failed, applying deterministic fallback: {}", ex.getMessage());
            }
        }

        String fallbackPolished = deterministicFallback(trimmed);
        return new PolishResult(trimmed, fallbackPolished, !fallbackPolished.equals(trimmed), targetModel, true);
    }

    private static List<Msg> buildMessages(String trimmed, String context, String language) {
        StringBuilder userPrompt = new StringBuilder();
        if (context != null && !context.isBlank()) {
            userPrompt.append("Context:\n").append(context.trim()).append("\n\n");
        }
        if (language != null && !language.isBlank()) {
            userPrompt.append("Target language: ").append(language.trim()).append("\n\n");
        }
        userPrompt.append("Original prompt:\n").append(trimmed);

        String systemPrompt =
                "You polish user prompts so they are clear, concise, and well-structured while strictly preserving the original intent. "
                        + "Keep the same language unless a target language is explicitly requested. "
                        + "Return ONLY the polished prompt text with no preamble or surrounding quotes.";
        return List.of(
                Msg.builder().role(MsgRole.SYSTEM).textContent(systemPrompt).build(),
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent(userPrompt.toString())
                        .build());
    }

    private static String extractText(List<ChatResponse> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ChatResponse chunk : chunks) {
            if (chunk == null || chunk.getContent() == null) {
                continue;
            }
            for (ContentBlock block : chunk.getContent()) {
                if (block instanceof TextBlock tb && tb.getText() != null) {
                    sb.append(tb.getText());
                }
            }
        }
        return sb.toString();
    }

    private static String deterministicFallback(String text) {
        String normalized = text.replaceAll("[ \\t\\u00A0]+", " ")
                .replaceAll(" *\\r?\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
        if (normalized.isEmpty()) {
            return text;
        }
        char first = normalized.charAt(0);
        if (first >= 'a' && first <= 'z') {
            normalized = Character.toUpperCase(first) + normalized.substring(1);
        }
        return normalized;
    }

    public record PolishResult(String original, String polished, boolean changed, String model, boolean fallback) {}
}
