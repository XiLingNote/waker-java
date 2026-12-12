package com.waker.runtime.media;

import java.util.Locale;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for backend AI image generation ({@code openai} | {@code gemini}).
 *
 * <p>Credentials stay exclusively on the host runtime and are never injected into sandbox containers.
 */
public record ImageGenerationProperties(
        boolean enabled,
        String provider,
        String baseUrl,
        String apiKey,
        String model,
        String defaultSize,
        int timeoutSeconds) {

    public static final String DEFAULT_PROVIDER = "openai";
    public static final String DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1";
    public static final String DEFAULT_GEMINI_BASE_URL = "https://generativelanguage.googleapis.com";
    public static final String DEFAULT_MODEL = "gpt-image-1";
    public static final String DEFAULT_SIZE = "1024x1024";
    public static final int DEFAULT_TIMEOUT_SECONDS = 120;
    public static final int MAX_TIMEOUT_SECONDS = 300;

    @ConstructorBinding
    public ImageGenerationProperties {
        if (provider == null || provider.isBlank()) {
            provider = DEFAULT_PROVIDER;
        } else {
            provider = provider.trim().toLowerCase(Locale.ROOT);
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "gemini".equals(provider) ? DEFAULT_GEMINI_BASE_URL : DEFAULT_OPENAI_BASE_URL;
        } else {
            baseUrl = baseUrl.trim();
        }
        if (apiKey == null) {
            apiKey = "";
        } else {
            apiKey = apiKey.trim();
        }
        if (model == null || model.isBlank()) {
            model = DEFAULT_MODEL;
        } else {
            model = model.trim();
        }
        if (defaultSize == null || defaultSize.isBlank()) {
            defaultSize = DEFAULT_SIZE;
        } else {
            defaultSize = defaultSize.trim();
        }
        if (timeoutSeconds <= 0) {
            timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        } else if (timeoutSeconds > MAX_TIMEOUT_SECONDS) {
            timeoutSeconds = MAX_TIMEOUT_SECONDS;
        }
    }

    public static ImageGenerationProperties defaults() {
        return new ImageGenerationProperties(
                false,
                DEFAULT_PROVIDER,
                DEFAULT_OPENAI_BASE_URL,
                "",
                DEFAULT_MODEL,
                DEFAULT_SIZE,
                DEFAULT_TIMEOUT_SECONDS);
    }

    public boolean isConfigured() {
        return enabled && apiKey != null && !apiKey.isBlank();
    }

    @Override
    public String toString() {
        return "ImageGenerationProperties["
                + "enabled=" + enabled
                + ", provider=" + provider
                + ", baseUrl=" + baseUrl
                + ", apiKey=" + (apiKey.isBlank() ? "<empty>" : "<redacted>")
                + ", model=" + model
                + ", defaultSize=" + defaultSize
                + ", timeoutSeconds=" + timeoutSeconds
                + "]";
    }
}
