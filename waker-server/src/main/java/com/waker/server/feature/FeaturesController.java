package com.waker.server.feature;

import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.server.auth.AuthProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes public backend capability flags and runtime metadata.
 */
@RestController
@RequestMapping("/api/features")
public final class FeaturesController {

    private final AuthProperties authProps;
    private final WakerRuntimeProperties runtimeProps;

    public FeaturesController(AuthProperties authProps, WakerRuntimeProperties runtimeProps) {
        this.authProps = Objects.requireNonNull(authProps, "authProps must not be null");
        this.runtimeProps = Objects.requireNonNull(runtimeProps, "runtimeProps must not be null");
    }

    @GetMapping
    public Map<String, Object> features() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("auth_enabled", authProps.isEnabled());
        result.put("allow_registration", authProps.allowRegistration());
        result.put("default_model", runtimeProps.defaultModel());
        result.put("llm_base_url", runtimeProps.llm().baseUrl());
        result.put("llm_mock_enabled", runtimeProps.llm().isMockEnabled());
        result.put("agui", true);
        result.put("digital_employees", true);
        result.put("proactive_signals", true);
        result.put("im_channels", true);
        result.put("hitl_approvals", true);
        result.put("team_collaboration", true);
        result.put("studio_enabled", runtimeProps.studio().enabled());
        return result;
    }
}
