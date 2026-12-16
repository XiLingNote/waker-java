package com.waker.server.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.server.auth.AuthContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for listing available models and resolving model/thinking options.
 */
@RestController
@RequestMapping("/api/models")
public final class ModelsController {

    private final ModelCatalogService modelCatalogService;

    public ModelsController(ModelCatalogService modelCatalogService) {
        this.modelCatalogService = Objects.requireNonNull(modelCatalogService, "modelCatalogService must not be null");
    }

    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> models =
                modelCatalogService.listModels().stream().map(this::toModelMap).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("models", models);
        response.put("default_model", modelCatalogService.defaultModel());
        response.put("llm_base_url", modelCatalogService.llmBaseUrl());
        response.put("llm_mock_enabled", modelCatalogService.isLlmMockEnabled());
        return response;
    }

    @PostMapping("/resolve")
    public Map<String, Object> resolve(@RequestBody(required = false) ModelResolveRequest request) {
        AuthContext.requireCurrentUser();
        String modelName = request == null ? null : request.modelName();
        Boolean thinkingEnabled = request == null ? null : request.thinkingEnabled();
        ModelCatalogService.ResolvedModel resolved = modelCatalogService.resolve(modelName, thinkingEnabled);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model_name", resolved.model().name());
        body.put("display_name", resolved.model().displayName());
        body.put("provider", resolved.model().provider());
        body.put("supports_thinking", resolved.model().supportsThinking());
        body.put("supports_vision", resolved.model().supportsVision());
        body.put("thinking_enabled", resolved.thinkingEnabled());
        body.put("llm_base_url", modelCatalogService.llmBaseUrl());
        return body;
    }

    private Map<String, Object> toModelMap(ModelCatalogService.ModelInfo info) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", info.name());
        map.put("display_name", info.displayName());
        map.put("provider", info.provider());
        map.put("supports_thinking", info.supportsThinking());
        map.put("supports_vision", info.supportsVision());
        map.put("context_window", info.contextWindow());
        map.put("is_default", info.isDefault());
        return map;
    }

    public record ModelResolveRequest(
            @JsonProperty("model_name") String modelName, @JsonProperty("thinking_enabled") Boolean thinkingEnabled) {}
}
