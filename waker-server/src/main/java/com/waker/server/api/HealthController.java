package com.waker.server.api;

import com.waker.common.limiter.PriorityLlmLimiter;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class HealthController {

    private final PriorityLlmLimiter llmLimiter;

    public HealthController(PriorityLlmLimiter llmLimiter) {
        this.llmLimiter = llmLimiter;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "UP",
                "service", "waker-java",
                "availableLlmPermits", llmLimiter.availablePermits());
    }
}
