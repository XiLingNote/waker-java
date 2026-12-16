package com.waker.server.model;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.config.WakerRuntimeProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Provides the catalog of available LLM models and resolves requested model/thinking configurations.
 */
@Service
public final class ModelCatalogService {

    private final WakerRuntimeProperties runtimeProperties;

    public ModelCatalogService(WakerRuntimeProperties runtimeProperties) {
        this.runtimeProperties = Objects.requireNonNull(runtimeProperties, "runtimeProperties must not be null");
    }

    public List<ModelInfo> listModels() {
        String defaultModel = runtimeProperties.defaultModel();
        Map<String, ModelInfo> catalog = new LinkedHashMap<>();
        register(catalog, "gpt-4o-mini", "GPT-4o Mini", "openai-compatible", false, true, 128_000, defaultModel);
        register(catalog, "gpt-4o", "GPT-4o", "openai-compatible", false, true, 128_000, defaultModel);
        register(catalog, "deepseek-chat", "DeepSeek V3 Chat", "openai-compatible", true, false, 128_000, defaultModel);
        register(catalog, "qwen-plus", "Qwen Plus", "openai-compatible", true, true, 131_072, defaultModel);
        register(
                catalog,
                "gemini-2.5-flash",
                "Gemini 2.5 Flash",
                "openai-compatible",
                true,
                true,
                1_048_576,
                defaultModel);
        register(
                catalog,
                "gemini-3.5-flash-lite",
                "Gemini 3.5 Flash Lite",
                "litellm",
                true,
                true,
                1_048_576,
                defaultModel);
        register(catalog, "gemini-4-hydrogen", "Gemini 4 Hydrogen", "litellm", true, true, 1_048_576, defaultModel);
        register(catalog, "gemini-3.8-flash", "Gemini 3.8 Flash", "litellm", true, true, 1_048_576, defaultModel);
        register(catalog, "gemma-4-31b-it", "Gemma 4 31B IT", "litellm", true, true, 262_144, defaultModel);
        register(
                catalog,
                "gemini-3.1-flash-lite",
                "Gemini 3.1 Flash Lite",
                "litellm",
                true,
                true,
                1_048_576,
                defaultModel);
        register(
                catalog,
                "gemini-flash-lite-latest",
                "Gemini Flash Lite Latest",
                "litellm",
                true,
                true,
                1_048_576,
                defaultModel);

        if (!catalog.containsKey(defaultModel)) {
            ModelInfo customDefault = new ModelInfo(defaultModel, defaultModel, "litellm", true, true, 128_000, true);
            List<ModelInfo> ordered = new ArrayList<>();
            ordered.add(customDefault);
            ordered.addAll(catalog.values());
            return List.copyOf(ordered);
        }
        return List.copyOf(catalog.values());
    }

    public String defaultModel() {
        return runtimeProperties.defaultModel();
    }

    public String llmBaseUrl() {
        return runtimeProperties.llm().baseUrl();
    }

    public boolean isLlmMockEnabled() {
        return runtimeProperties.llm().isMockEnabled();
    }

    public ResolvedModel resolve(String requestedModel, Boolean requestedThinking) {
        String target = (requestedModel == null || requestedModel.isBlank())
                ? runtimeProperties.defaultModel()
                : requestedModel.trim();
        ModelInfo matched = listModels().stream()
                .filter(m -> m.name().equals(target))
                .findFirst()
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Unknown model: " + target));
        boolean thinkingEnabled = matched.supportsThinking() && Boolean.TRUE.equals(requestedThinking);
        return new ResolvedModel(matched, thinkingEnabled);
    }

    private void register(
            Map<String, ModelInfo> catalog,
            String name,
            String displayName,
            String provider,
            boolean supportsThinking,
            boolean supportsVision,
            int contextWindow,
            String defaultModel) {
        catalog.put(
                name,
                new ModelInfo(
                        name,
                        displayName,
                        provider,
                        supportsThinking,
                        supportsVision,
                        contextWindow,
                        name.equals(defaultModel)));
    }

    public record ModelInfo(
            String name,
            String displayName,
            String provider,
            boolean supportsThinking,
            boolean supportsVision,
            int contextWindow,
            boolean isDefault) {}

    public record ResolvedModel(ModelInfo model, boolean thinkingEnabled) {}
}
