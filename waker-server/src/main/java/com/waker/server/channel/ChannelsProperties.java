package com.waker.server.channel;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed configuration for Waker IM channels ({@code waker.channels.*}) with safe defaults
 * so no shared YAML modifications are required.
 */
@ConfigurationProperties(prefix = "waker.channels")
public record ChannelsProperties(
        Boolean enabled,
        Boolean proactiveDispatchEnabled,
        Long pollIntervalMs,
        Integer connectCodeTtlSeconds,
        Integer maxPendingConnectCodes,
        String secretEncryptionKey,
        List<String> botAliases,
        DingTalkConfig dingtalk,
        WechatConfig wechat) {

    public ChannelsProperties {
        enabled = enabled == null ? Boolean.TRUE : enabled;
        proactiveDispatchEnabled = proactiveDispatchEnabled == null ? Boolean.FALSE : proactiveDispatchEnabled;
        pollIntervalMs = (pollIntervalMs == null || pollIntervalMs < 100L) ? 30_000L : pollIntervalMs;
        connectCodeTtlSeconds =
                (connectCodeTtlSeconds == null || connectCodeTtlSeconds <= 0) ? 600 : connectCodeTtlSeconds;
        maxPendingConnectCodes =
                (maxPendingConnectCodes == null || maxPendingConnectCodes <= 0) ? 5 : maxPendingConnectCodes;
        secretEncryptionKey = secretEncryptionKey == null ? "" : secretEncryptionKey.trim();
        botAliases = botAliases == null ? List.of() : List.copyOf(botAliases);
        dingtalk = dingtalk == null ? DingTalkConfig.defaults() : dingtalk;
        wechat = wechat == null ? WechatConfig.defaults() : wechat;
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    public boolean isProactiveDispatchEnabled() {
        return Boolean.TRUE.equals(proactiveDispatchEnabled);
    }

    public static ChannelsProperties defaults() {
        return new ChannelsProperties(
                true, false, 30_000L, 600, 5, "", List.of(), DingTalkConfig.defaults(), WechatConfig.defaults());
    }

    public record DingTalkConfig(Boolean enabled, String clientId, String clientSecret, String allowedUsers) {
        public DingTalkConfig {
            enabled = enabled == null ? Boolean.TRUE : enabled;
            clientId = clientId == null ? "" : clientId.trim();
            clientSecret = clientSecret == null ? "" : clientSecret.trim();
            allowedUsers = allowedUsers == null ? "" : allowedUsers.trim();
        }

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }

        public static DingTalkConfig defaults() {
            return new DingTalkConfig(true, "", "", "");
        }
    }

    public record WechatConfig(Boolean enabled, String botToken, String baseUrl, String allowedUsers) {
        public WechatConfig {
            enabled = enabled == null ? Boolean.TRUE : enabled;
            botToken = botToken == null ? "" : botToken.trim();
            baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "https://ilinkai.weixin.qq.com" : baseUrl.trim();
            allowedUsers = allowedUsers == null ? "" : allowedUsers.trim();
        }

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }

        public static WechatConfig defaults() {
            return new WechatConfig(true, "", "https://ilinkai.weixin.qq.com", "");
        }
    }
}
