package com.waker.server.channel;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.runtime.cluster.ClusterLeaseCoordinator;
import com.waker.server.channel.core.ChannelCapabilities;
import com.waker.server.channel.core.ChannelService;
import com.waker.server.channel.policy.ProactiveImDispatcher;
import com.waker.server.channel.wechat.WechatQrLoginManager;
import com.waker.storage.channel.ChannelConnectCodeRepository;
import com.waker.storage.channel.ChannelConnectionRecord;
import com.waker.storage.channel.ChannelConnectionRepository;
import com.waker.storage.channel.ChannelRuntimeConfigRecord;
import com.waker.storage.channel.ChannelRuntimeConfigRepository;
import com.waker.storage.channel.ChannelSecretCrypto;
import com.waker.storage.signal.ProactiveDigestRecord;
import com.waker.storage.signal.ProactiveDigestRepository;
import jakarta.annotation.PostConstruct;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Application service backing {@code /api/channels/*} browser and admin APIs, runtime credential lifecycle,
 * {@code /connect} binding codes, WeChat QR login, and proactive IM digest dispatch.
 */
public final class ChannelGatewayService {

    private static final Logger log = LoggerFactory.getLogger(ChannelGatewayService.class);
    private static final String MASKED_CREDENTIAL = ChannelSecretCrypto.MASKED_VALUE;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private final ChannelsProperties properties;
    private final ChannelService channelService;
    private final WechatQrLoginManager wechatQrLoginManager;
    private final ChannelConnectionRepository connectionRepository;
    private final ChannelConnectCodeRepository connectCodeRepository;
    private final ChannelRuntimeConfigRepository runtimeConfigRepository;
    private final ProactiveImDispatcher proactiveImDispatcher;
    private final ProactiveDigestRepository proactiveDigestRepository;
    private final ClusterLeaseCoordinator leaseCoordinator;
    private final boolean clusterSingleActive;

    public ChannelGatewayService(
            ChannelsProperties properties,
            ChannelService channelService,
            WechatQrLoginManager wechatQrLoginManager,
            ChannelConnectionRepository connectionRepository,
            ChannelConnectCodeRepository connectCodeRepository,
            ChannelRuntimeConfigRepository runtimeConfigRepository,
            ProactiveImDispatcher proactiveImDispatcher,
            ProactiveDigestRepository proactiveDigestRepository) {
        this(
                properties,
                channelService,
                wechatQrLoginManager,
                connectionRepository,
                connectCodeRepository,
                runtimeConfigRepository,
                proactiveImDispatcher,
                proactiveDigestRepository,
                null,
                false);
    }

    public ChannelGatewayService(
            ChannelsProperties properties,
            ChannelService channelService,
            WechatQrLoginManager wechatQrLoginManager,
            ChannelConnectionRepository connectionRepository,
            ChannelConnectCodeRepository connectCodeRepository,
            ChannelRuntimeConfigRepository runtimeConfigRepository,
            ProactiveImDispatcher proactiveImDispatcher,
            ProactiveDigestRepository proactiveDigestRepository,
            ClusterLeaseCoordinator leaseCoordinator,
            boolean clusterSingleActive) {
        this.properties = properties == null ? ChannelsProperties.defaults() : properties;
        this.channelService = Objects.requireNonNull(channelService, "channelService must not be null");
        this.wechatQrLoginManager =
                Objects.requireNonNull(wechatQrLoginManager, "wechatQrLoginManager must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.connectCodeRepository =
                Objects.requireNonNull(connectCodeRepository, "connectCodeRepository must not be null");
        this.runtimeConfigRepository =
                Objects.requireNonNull(runtimeConfigRepository, "runtimeConfigRepository must not be null");
        this.proactiveImDispatcher = proactiveImDispatcher;
        this.proactiveDigestRepository = proactiveDigestRepository;
        this.leaseCoordinator = leaseCoordinator;
        this.clusterSingleActive = clusterSingleActive;
    }

    @PostConstruct
    public void bootstrapConfiguredChannels() {
        if (!properties.isEnabled()) {
            return;
        }
        if (clusterSingleActive && leaseCoordinator != null) {
            Duration leaseTtl = Duration.ofMillis(Math.max(properties.pollIntervalMs() * 2L, 20_000L));
            if (!leaseCoordinator.tryAcquireOrRenewLease("channels:stream-leader", leaseTtl)) {
                log.info("Skipping IM stream bootstrap on standby replica node={}", leaseCoordinator.nodeId());
                return;
            }
        }
        startConfiguredChannels();
    }

    public void startConfiguredChannels() {
        if (!properties.isEnabled()) {
            return;
        }
        for (String provider : ChannelCapabilities.supportedProviders()) {
            if (!isProviderEnabledInProperties(provider)) {
                continue;
            }
            Map<String, Object> merged = loadEffectiveRuntimeConfig(provider);
            if (ChannelCapabilities.isRuntimeConfigured(provider, merged)) {
                boolean started = channelService.configureChannel(provider, merged);
                log.info("Bootstrap IM channel provider={} started={}", provider, started);
            }
        }
    }

    public Map<String, Object> getChannelsStatus() {
        return channelService.getStatus();
    }

    public Map<String, Object> restartChannel(String provider) {
        String normalized = normalizeProvider(provider);
        boolean ok = channelService.restartChannel(normalized);
        return Map.of(
                "success",
                ok,
                "message",
                ok ? "Channel " + normalized + " restarted successfully" : "Failed to restart channel " + normalized);
    }

    public Map<String, Object> listProviders(String ownerUserId) {
        List<ChannelConnectionRecord> userConnections =
                properties.isEnabled() ? connectionRepository.listByOwner(ownerUserId) : List.of();
        Map<String, ChannelConnectionRecord> newestByProvider = new LinkedHashMap<>();
        for (ChannelConnectionRecord record : userConnections) {
            newestByProvider.putIfAbsent(record.provider(), record);
        }

        List<Map<String, Object>> providers = new ArrayList<>();
        for (String provider : ChannelCapabilities.supportedProviders()) {
            if (!isProviderEnabledInProperties(provider)) {
                continue;
            }
            providers.add(buildProviderView(provider, newestByProvider.get(provider)));
        }
        return Map.of("enabled", properties.isEnabled(), "providers", providers);
    }

    public Map<String, Object> listConnections(String ownerUserId) {
        if (!properties.isEnabled()) {
            return Map.of("connections", List.of());
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ChannelConnectionRecord rec : connectionRepository.listByOwner(ownerUserId)) {
            Map<String, Object> meta = parseMap(rec.metadataJson());
            meta.remove("context_token");
            meta.remove("session_webhook");
            meta.remove("bot_token");
            meta.remove("client_secret");
            meta.remove("app_secret");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rec.id());
            item.put("provider", rec.provider());
            item.put("status", rec.status());
            item.put("external_account_id", rec.externalAccountId());
            item.put("external_account_name", rec.externalAccountName());
            item.put("workspace_id", rec.workspaceId());
            item.put("workspace_name", rec.workspaceName());
            item.put("scopes", parseList(rec.scopesJson()));
            item.put("metadata", meta);
            rows.add(item);
        }
        return Map.of("connections", rows);
    }

    public void disconnectConnection(String connectionId, String ownerUserId) {
        requireEnabled();
        int updated = connectionRepository.disconnectByIdAndOwner(connectionId, ownerUserId);
        if (updated == 0) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Channel connection not found");
        }
    }

    public Map<String, Object> createConnectCode(String provider, String ownerUserId, String groupName) {
        requireEnabled();
        ChannelCapabilities.ProviderSpec spec = requireKnownProvider(provider);
        if (!isProviderEnabledInProperties(spec.provider())) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Channel provider is not enabled");
        }
        Map<String, Object> effective = loadEffectiveRuntimeConfig(spec.provider());
        if (!ChannelCapabilities.isRuntimeConfigured(spec.provider(), effective)) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Enter the required " + spec.displayName() + " credentials to connect this channel.");
        }
        if (!channelService.isChannelRunning(spec.provider())) {
            channelService.configureChannel(spec.provider(), effective);
        }
        if (groupName != null && !groupName.isBlank() && !spec.proactiveGroupNotifications()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "This channel does not support notification group names.");
        }

        String code = generateBindingCode();
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(properties.connectCodeTtlSeconds());
        String metadataJson = (groupName != null && !groupName.isBlank())
                ? JsonUtils.toJson(Map.of("notification_group_name", groupName.trim()))
                : "{}";

        boolean created = connectCodeRepository.createWithinCap(
                ownerUserId, spec.provider(), code, expiresAt, properties.maxPendingConnectCodes(), now, metadataJson);
        if (!created) {
            throw new WakerException(
                    ErrorCode.RATE_LIMITED,
                    "Too many pending channel connection codes. Wait for existing codes to expire or use one of them.");
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("provider", spec.provider());
        resp.put("mode", spec.authMode());
        resp.put("url", null);
        resp.put("code", code);
        resp.put("instruction", "Send /connect " + code + " to the Waker " + spec.displayName() + " bot.");
        resp.put("expires_in", properties.connectCodeTtlSeconds());
        return resp;
    }

    public Map<String, Object> configureRuntime(String provider, Map<String, String> values) {
        requireEnabled();
        ChannelCapabilities.ProviderSpec spec = requireKnownProvider(provider);
        if (!isProviderEnabledInProperties(spec.provider())) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Channel provider is not enabled");
        }
        if ("wechat".equals(spec.provider())) {
            return wechatQrLoginManager.runUnderMutationLock(() -> applyRuntimeConfig(spec, values));
        }
        return applyRuntimeConfig(spec, values);
    }

    public Map<String, Object> deleteRuntimeConfig(String provider) {
        requireEnabled();
        ChannelCapabilities.ProviderSpec spec = requireKnownProvider(provider);
        if ("wechat".equals(spec.provider())) {
            return wechatQrLoginManager.runUnderMutationLock(() -> removeRuntimeConfig(spec));
        }
        return removeRuntimeConfig(spec);
    }

    public Map<String, Object> startWechatQrLogin(String adminUserId) {
        requireEnabled();
        if (!isProviderEnabledInProperties("wechat")) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "WeChat channel connections are disabled");
        }
        Map<String, Object> current = loadEffectiveRuntimeConfig("wechat");
        WechatQrLoginManager.QrLoginSnapshot snapshot = wechatQrLoginManager.start(adminUserId, current);
        return toQrResponse(snapshot);
    }

    public Map<String, Object> pollWechatQrLogin(String adminUserId, String sessionId, String verifyCode) {
        requireEnabled();
        if (!isProviderEnabledInProperties("wechat")) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "WeChat channel connections are disabled");
        }
        requireKnownProvider("wechat");
        WechatQrLoginManager.QrLoginSnapshot snapshot =
                wechatQrLoginManager.poll(adminUserId, sessionId, verifyCode, credentials -> {
                    Map<String, Object> runtimeConfig = new LinkedHashMap<>(loadEffectiveRuntimeConfig("wechat"));
                    runtimeConfig.putAll(credentials);
                    runtimeConfig.put("enabled", true);
                    boolean started = channelService.configureChannel("wechat", runtimeConfig);
                    if (!started) {
                        throw new WakerException(
                                ErrorCode.INVALID_ARGUMENT, "Failed to start WeChat channel with QR credentials.");
                    }
                    runtimeConfigRepository.save("wechat", true, JsonUtils.toJson(runtimeConfig));
                    return buildProviderView("wechat", null);
                });
        return toQrResponse(snapshot);
    }

    public void cancelWechatQrLogin(String adminUserId, String sessionId) {
        requireEnabled();
        wechatQrLoginManager.cancel(adminUserId, sessionId);
    }

    public Map<String, Object> dispatchPendingDigests(int limit) {
        requireEnabled();
        if (proactiveImDispatcher == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Proactive IM dispatcher is unavailable");
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        ProactiveImDispatcher.DispatchResult result = proactiveImDispatcher.dispatchPendingOutbox(safeLimit);
        return Map.of(
                "processed", result.processedCount(),
                "sent", result.sentCount(),
                "failed", result.failedCount(),
                "skipped", result.skippedCount());
    }

    public Map<String, Object> dispatchSingleDigest(String digestId, String userId, boolean isAdmin) {
        requireEnabled();
        if (proactiveImDispatcher == null || proactiveDigestRepository == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Proactive IM dispatcher is unavailable");
        }
        ProactiveDigestRecord digest = (isAdmin
                        ? proactiveDigestRepository.findById(digestId)
                        : proactiveDigestRepository.findByIdAndUser(digestId, userId))
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Proactive digest not found: " + digestId));
        boolean delivered = proactiveImDispatcher.dispatchDigest(digest);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("digest_id", digest.id());
        resp.put("session_id", digest.sessionId());
        resp.put("delivered", delivered);
        if (!delivered) {
            resp.put(
                    "reason",
                    "No running IM channel or valid delivery receipt for channel=" + digest.deliveryChannel());
        }
        return resp;
    }

    private Map<String, Object> applyRuntimeConfig(
            ChannelCapabilities.ProviderSpec spec, Map<String, String> submittedValues) {
        Map<String, Object> existing = loadEffectiveRuntimeConfig(spec.provider());
        Map<String, Object> nextConfig = new LinkedHashMap<>(existing);
        Map<String, String> input = submittedValues == null ? Map.of() : submittedValues;

        List<String> missing = new ArrayList<>();
        for (ChannelCapabilities.CredentialField field : spec.credentialFields()) {
            boolean provided = input.containsKey(field.name());
            String raw = input.getOrDefault(field.name(), "");
            if ("password".equals(field.type()) && MASKED_CREDENTIAL.equals(raw)) {
                String existingVal = stringObj(existing.get(field.name()));
                if (!existingVal.isEmpty()) {
                    nextConfig.put(field.name(), existingVal);
                    continue;
                }
            }
            if (!field.required() && !provided) {
                continue;
            }
            String cleaned = raw == null ? "" : raw.trim();
            if (field.required() && cleaned.isEmpty()) {
                missing.add(field.label());
            } else if (cleaned.isEmpty()) {
                nextConfig.remove(field.name());
            } else {
                nextConfig.put(field.name(), cleaned);
            }
        }
        if (!missing.isEmpty()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Missing required channel configuration: " + String.join(", ", missing));
        }
        nextConfig.put("enabled", true);

        boolean started = channelService.configureChannel(spec.provider(), nextConfig);
        if (!started) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Failed to start " + spec.displayName() + " channel. Check the values and try again.");
        }
        runtimeConfigRepository.save(spec.provider(), true, JsonUtils.toJson(nextConfig));
        return buildProviderView(spec.provider(), null);
    }

    private Map<String, Object> removeRuntimeConfig(ChannelCapabilities.ProviderSpec spec) {
        boolean stopped = channelService.removeChannel(spec.provider());
        if (!stopped) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Failed to stop " + spec.displayName() + " channel. Try again.");
        }
        connectionRepository.disconnectAllByProvider(spec.provider());
        runtimeConfigRepository.deleteByProvider(spec.provider());
        return buildProviderView(spec.provider(), null);
    }

    private Map<String, Object> buildProviderView(String provider, ChannelConnectionRecord connection) {
        ChannelCapabilities.ProviderSpec spec = requireKnownProvider(provider);
        Map<String, Object> effective = loadEffectiveRuntimeConfig(provider);
        boolean enabled = isProviderEnabledInProperties(provider);
        boolean configured = ChannelCapabilities.isRuntimeConfigured(provider, effective);
        boolean running = channelService.isChannelRunning(provider);

        String unavailableReason = null;
        if (enabled && !configured) {
            unavailableReason = "Enter the required " + spec.displayName() + " credentials to connect this channel.";
        } else if (enabled && configured && !running) {
            unavailableReason = spec.displayName()
                    + " channel is configured but is not running. Check the credentials and service logs.";
        }

        String connectionStatus;
        if (unavailableReason != null) {
            connectionStatus = (connection != null && !"connected".equals(connection.status()))
                    ? connection.status()
                    : "not_connected";
        } else if (connection != null) {
            connectionStatus = connection.status();
        } else {
            connectionStatus = "not_connected";
        }

        Map<String, String> maskedValues = new LinkedHashMap<>();
        for (ChannelCapabilities.CredentialField field : spec.credentialFields()) {
            String value = stringObj(effective.get(field.name()));
            if (!value.isEmpty()) {
                maskedValues.put(field.name(), "password".equals(field.type()) ? MASKED_CREDENTIAL : value);
            }
        }

        List<Map<String, Object>> fieldDtos = new ArrayList<>();
        for (ChannelCapabilities.CredentialField f : spec.credentialFields()) {
            Map<String, Object> fieldDto = new LinkedHashMap<>();
            fieldDto.put("name", f.name());
            fieldDto.put("label", f.label());
            fieldDto.put("type", f.type());
            fieldDto.put("required", f.required());
            fieldDto.put("placeholder", f.placeholder());
            fieldDtos.add(fieldDto);
        }

        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("provider", spec.provider());
        dto.put("display_name", spec.displayName());
        dto.put("description", spec.description());
        dto.put("enabled", enabled);
        dto.put("configured", configured);
        dto.put("running", running);
        dto.put("connectable", enabled && configured && unavailableReason == null);
        dto.put("unavailable_reason", unavailableReason);
        dto.put("auth_mode", spec.authMode());
        dto.put("connection_status", connectionStatus);
        dto.put("credential_fields", fieldDtos);
        dto.put("credential_values", maskedValues);
        dto.put("proactive_notifications", spec.proactiveNotifications());
        dto.put("proactive_group_notifications", spec.proactiveGroupNotifications());
        return dto;
    }

    private Map<String, Object> loadEffectiveRuntimeConfig(String provider) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if ("dingtalk".equals(provider)) {
            ChannelsProperties.DingTalkConfig dt = properties.dingtalk();
            merged.put("enabled", dt.isEnabled());
            if (!dt.clientId().isEmpty()) {
                merged.put("client_id", dt.clientId());
            }
            if (!dt.clientSecret().isEmpty()) {
                merged.put("client_secret", dt.clientSecret());
            }
            if (!dt.allowedUsers().isEmpty()) {
                merged.put("allowed_users", dt.allowedUsers());
            }
        } else if ("feishu".equals(provider)) {
            ChannelsProperties.FeishuConfig fs = properties.feishu();
            merged.put("enabled", fs.isEnabled());
            if (!fs.appId().isEmpty()) {
                merged.put("app_id", fs.appId());
            }
            if (!fs.appSecret().isEmpty()) {
                merged.put("app_secret", fs.appSecret());
            }
            if (!fs.allowedUsers().isEmpty()) {
                merged.put("allowed_users", fs.allowedUsers());
            }
        } else if ("wechat".equals(provider)) {
            ChannelsProperties.WechatConfig wx = properties.wechat();
            merged.put("enabled", wx.isEnabled());
            merged.put("base_url", wx.baseUrl());
            if (!wx.botToken().isEmpty()) {
                merged.put("bot_token", wx.botToken());
            }
            if (!wx.allowedUsers().isEmpty()) {
                merged.put("allowed_users", wx.allowedUsers());
            }
        }
        Optional<ChannelRuntimeConfigRecord> dbOverride = runtimeConfigRepository.findByProvider(provider);
        if (dbOverride.isPresent()) {
            merged.putAll(parseMap(dbOverride.get().configJson()));
            merged.put("enabled", dbOverride.get().enabled());
        }
        return merged;
    }

    private boolean isProviderEnabledInProperties(String provider) {
        if (!properties.isEnabled()) {
            return false;
        }
        return switch (provider) {
            case "dingtalk" -> properties.dingtalk().isEnabled();
            case "feishu" -> properties.feishu().isEnabled();
            case "wechat" -> properties.wechat().isEnabled();
            default -> false;
        };
    }

    private void requireEnabled() {
        if (!properties.isEnabled()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Channel connections are disabled");
        }
    }

    private static ChannelCapabilities.ProviderSpec requireKnownProvider(String provider) {
        String normalized = normalizeProvider(provider);
        return ChannelCapabilities.findSpec(normalized)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Unknown channel provider"));
    }

    private static String normalizeProvider(String provider) {
        return provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
    }

    private static String generateBindingCode() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Map<String, Object> toQrResponse(WechatQrLoginManager.QrLoginSnapshot snapshot) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", snapshot.id());
        map.put("status", snapshot.status());
        map.put("qrcode_content", snapshot.qrcodeContent());
        map.put("expires_in", snapshot.expiresIn());
        map.put("provider", snapshot.provider());
        map.put("error", snapshot.error());
        return map;
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(json, MAP_TYPE);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private static List<String> parseList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JsonUtils.fromJson(json, LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static String stringObj(Object v) {
        return v == null ? "" : v.toString().trim();
    }
}
