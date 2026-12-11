package com.waker.server.channel.core;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Static provider metadata and credential field declarations for supported IM channels.
 */
public final class ChannelCapabilities {

    public record CredentialField(String name, String label, String type, boolean required) {}

    public record ProviderSpec(
            String provider,
            String displayName,
            String authMode,
            List<CredentialField> credentialFields,
            List<String> requiredKeys,
            boolean proactiveNotifications,
            boolean proactiveGroupNotifications) {}

    private static final Map<String, ProviderSpec> SPECS = Map.of(
            "dingtalk",
            new ProviderSpec(
                    "dingtalk",
                    "DingTalk",
                    "binding_code",
                    List.of(
                            new CredentialField("client_id", "Client ID", "text", true),
                            new CredentialField("client_secret", "Client secret", "password", true)),
                    List.of("client_id", "client_secret"),
                    true,
                    true),
            "wechat",
            new ProviderSpec(
                    "wechat",
                    "WeChat",
                    "binding_code",
                    List.of(new CredentialField("bot_token", "Bot token", "password", true)),
                    List.of("bot_token"),
                    true,
                    false));

    private static final List<String> ORDERED_PROVIDERS = List.of("dingtalk", "wechat");

    private ChannelCapabilities() {}

    public static List<String> supportedProviders() {
        return ORDERED_PROVIDERS;
    }

    public static Optional<ProviderSpec> findSpec(String provider) {
        if (provider == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(SPECS.get(provider.trim().toLowerCase(Locale.ROOT)));
    }

    public static boolean isRuntimeConfigured(String provider, Map<String, Object> runtimeConfig) {
        if (runtimeConfig == null || runtimeConfig.isEmpty()) {
            return false;
        }
        Object enabled = runtimeConfig.get("enabled");
        if (enabled instanceof Boolean b && !b) {
            return false;
        }
        Optional<ProviderSpec> specOpt = findSpec(provider);
        if (specOpt.isEmpty()) {
            return false;
        }
        for (String key : specOpt.get().requiredKeys()) {
            Object val = runtimeConfig.get(key);
            if (val == null || val.toString().isBlank()) {
                return false;
            }
        }
        return true;
    }
}
