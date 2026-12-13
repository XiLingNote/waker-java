package com.waker.server.channel.core;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Static provider metadata and credential field declarations for supported IM channels.
 */
public final class ChannelCapabilities {

    public record CredentialField(String name, String label, String type, boolean required, String placeholder) {
        public CredentialField {
            placeholder = placeholder == null ? "" : placeholder;
        }

        public CredentialField(String name, String label, String type, boolean required) {
            this(name, label, type, required, "");
        }
    }

    public record ProviderSpec(
            String provider,
            String displayName,
            String description,
            String authMode,
            List<CredentialField> credentialFields,
            List<String> requiredKeys,
            boolean proactiveNotifications,
            boolean proactiveGroupNotifications) {
        public ProviderSpec {
            description = description == null ? "" : description;
        }

        public ProviderSpec(
                String provider,
                String displayName,
                String authMode,
                List<CredentialField> credentialFields,
                List<String> requiredKeys,
                boolean proactiveNotifications,
                boolean proactiveGroupNotifications) {
            this(
                    provider,
                    displayName,
                    "",
                    authMode,
                    credentialFields,
                    requiredKeys,
                    proactiveNotifications,
                    proactiveGroupNotifications);
        }
    }

    private static final Map<String, ProviderSpec> SPECS = Map.of(
            "dingtalk",
            new ProviderSpec(
                    "dingtalk",
                    "DingTalk",
                    "Connect via DingTalk Stream Push (no public IP required). Supports 1:1 chats, group @mentions, and proactive briefings.",
                    "binding_code",
                    List.of(
                            new CredentialField("client_id", "Client ID", "text", true, "dingxxxxxxxxxxxx"),
                            new CredentialField(
                                    "client_secret", "Client secret", "password", true, "Enter DingTalk AppSecret"),
                            new CredentialField(
                                    "allowed_users",
                                    "Allowed users",
                                    "text",
                                    false,
                                    "Comma-separated staffIds (optional)")),
                    List.of("client_id", "client_secret"),
                    true,
                    true),
            "feishu",
            new ProviderSpec(
                    "feishu",
                    "Feishu / Lark",
                    "Connect via Feishu WebSocket long connection (no public IP required). Supports interactive cards, group chats, and proactive briefings.",
                    "binding_code",
                    List.of(
                            new CredentialField("app_id", "App ID", "text", true, "cli_xxxxxxxxxxxx"),
                            new CredentialField(
                                    "app_secret", "App secret", "password", true, "Enter Feishu App Secret"),
                            new CredentialField(
                                    "allowed_users",
                                    "Allowed users",
                                    "text",
                                    false,
                                    "Comma-separated open_ids or user_ids (optional)")),
                    List.of("app_id", "app_secret"),
                    true,
                    true),
            "wechat",
            new ProviderSpec(
                    "wechat",
                    "WeChat",
                    "Connect via WeChat iLink long polling or QR code login. Supports 1:1 chats and proactive briefings.",
                    "binding_code",
                    List.of(
                            new CredentialField(
                                    "bot_token",
                                    "Bot token",
                                    "password",
                                    true,
                                    "Enter WeChat iLink bot token or scan QR"),
                            new CredentialField(
                                    "allowed_users",
                                    "Allowed users",
                                    "text",
                                    false,
                                    "Comma-separated WeChat user IDs (optional)")),
                    List.of("bot_token"),
                    true,
                    false));

    private static final List<String> ORDERED_PROVIDERS = List.of("dingtalk", "feishu", "wechat");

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
