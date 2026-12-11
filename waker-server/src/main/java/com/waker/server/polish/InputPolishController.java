package com.waker.server.polish;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.server.auth.AuthContext;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoint for polishing draft user prompts.
 */
@RestController
@RequestMapping("/api/input-polish")
public final class InputPolishController {

    private final InputPolishService inputPolishService;

    public InputPolishController(InputPolishService inputPolishService) {
        this.inputPolishService = Objects.requireNonNull(inputPolishService, "inputPolishService must not be null");
    }

    @PostMapping
    public Map<String, Object> polish(@RequestBody(required = false) PolishRequest request) {
        AuthContext.requireCurrentUser();
        String text = request == null ? null : request.text();
        String context = request == null ? null : request.context();
        String language = request == null ? null : request.language();
        String modelName = request == null ? null : request.modelName();
        InputPolishService.PolishResult result = inputPolishService.polish(text, context, language, modelName);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("original", result.original());
        body.put("polished", result.polished());
        body.put("changed", result.changed());
        body.put("model", result.model());
        body.put("fallback", result.fallback());
        return body;
    }

    public record PolishRequest(
            String text, String context, String language, @JsonProperty("model_name") String modelName) {}
}
