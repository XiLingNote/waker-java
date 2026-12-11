package com.waker.server.channel.wechat;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Browser-facing WeChat QR login session state machine.
 *
 * <p>Uses {@link ReentrantLock} (virtual-thread safe) and enforces strict {@code *.weixin.qq.com} origin validation
 * so untrusted upstream redirects can never exfiltrate bot tokens.
 */
public final class WechatQrLoginManager {

    private static final Logger log = LoggerFactory.getLogger(WechatQrLoginManager.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<String> ACTIVE_STATUSES = Set.of("pending", "scanned", "verification_required");
    private static final Pattern WECHAT_ORIGIN_PATTERN =
            Pattern.compile("^https://(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?\\.)+weixin\\.qq\\.com/?$");
    private static final Pattern VERIFY_CODE_PATTERN = Pattern.compile("^[0-9]{1,16}$");
    private static final Duration SESSION_TTL = Duration.ofSeconds(180);
    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(35);

    private final WechatApiClient apiClient;
    private final ReentrantLock lock = new ReentrantLock();
    private QrSession currentSession;

    public WechatQrLoginManager(WechatApiClient apiClient) {
        this.apiClient = Objects.requireNonNull(apiClient, "apiClient must not be null");
    }

    public WechatQrLoginManager() {
        this(new WechatApiClient.HttpWechatApiClient());
    }

    public static String validateWechatApiOrigin(String value) {
        if (value == null || !WECHAT_ORIGIN_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid WeChat API origin");
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    /**
     * Runs a runtime-config mutation under the shared lock, invalidating any in-flight QR session.
     */
    public <T> T runUnderMutationLock(Supplier<T> action) {
        lock.lock();
        try {
            currentSession = null;
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public QrLoginSnapshot start(String ownerUserId, Map<String, Object> currentConfig) {
        QrSession created;
        lock.lock();
        try {
            Instant now = Instant.now();
            if (currentSession != null
                    && !currentSession.owner.equals(ownerUserId)
                    && currentSession.expiresAt.isAfter(now)
                    && ACTIVE_STATUSES.contains(currentSession.status)) {
                throw new WakerException(
                        ErrorCode.CONFLICT, "Another administrator is connecting WeChat. Try again later.");
            }
            String baseUrl = stringVal(currentConfig, "base_url", WechatApiClient.DEFAULT_BASE_URL);
            created = new QrSession(generateSessionId(), ownerUserId, baseUrl, now.plus(SESSION_TTL));
            currentSession = created;
        } finally {
            lock.unlock();
        }

        Map<String, Object> data;
        try {
            data = apiClient.requestLoginQrCode(created.baseUrl);
        } catch (Exception ex) {
            created.status = "failed";
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Unable to request a WeChat QR code. Try again.", ex);
        }

        lock.lock();
        try {
            QrSession active = requireOwnedSessionLocked(ownerUserId, created.id);
            String qrcode = stringVal(data, "qrcode", "");
            String content = stringVal(data, "qrcode_img_content", "");
            if (qrcode.isEmpty() || content.isEmpty() || content.getBytes(StandardCharsets.UTF_8).length > 2048) {
                active.status = "failed";
                throw new WakerException(ErrorCode.UPSTREAM_ERROR, "WeChat returned an invalid QR code. Try again.");
            }
            active.qrcode = qrcode;
            active.qrcodeContent = content;
            return active.toSnapshot();
        } finally {
            lock.unlock();
        }
    }

    public QrLoginSnapshot poll(
            String ownerUserId,
            String sessionId,
            String verifyCode,
            Function<Map<String, String>, Map<String, Object>> applyCredentials) {
        QrSession session;
        String baseUrl;
        String qrcode;
        String submittedCode;

        lock.lock();
        try {
            session = requireOwnedSessionLocked(ownerUserId, sessionId);
            if (!ACTIVE_STATUSES.contains(session.status)) {
                return session.toSnapshot();
            }
            if (verifyCode != null) {
                if (!"verification_required".equals(session.status)
                        || !VERIFY_CODE_PATTERN.matcher(verifyCode).matches()) {
                    throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Enter the digits shown in WeChat.");
                }
                session.verifyCode = verifyCode;
            }
            baseUrl = session.baseUrl;
            qrcode = session.qrcode;
            submittedCode = session.verifyCode;
        } finally {
            lock.unlock();
        }

        Map<String, Object> data;
        try {
            data = apiClient.requestLoginStatus(baseUrl, qrcode, submittedCode, POLL_TIMEOUT);
        } catch (IOException ex) {
            lock.lock();
            try {
                QrSession active = requireOwnedSessionLocked(ownerUserId, sessionId);
                if (ACTIVE_STATUSES.contains(active.status)) {
                    active.error = "network";
                }
                return active.toSnapshot();
            } finally {
                lock.unlock();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            lock.lock();
            try {
                QrSession active = requireOwnedSessionLocked(ownerUserId, sessionId);
                if (ACTIVE_STATUSES.contains(active.status)) {
                    active.error = "network";
                }
                return active.toSnapshot();
            } finally {
                lock.unlock();
            }
        } catch (Exception ex) {
            lock.lock();
            try {
                QrSession active = requireOwnedSessionLocked(ownerUserId, sessionId);
                active.status = "failed";
                active.error = "invalid_response";
                active.verifyCode = null;
                return active.toSnapshot();
            } finally {
                lock.unlock();
            }
        }

        lock.lock();
        try {
            QrSession active = requireOwnedSessionLocked(ownerUserId, sessionId);
            if (!ACTIVE_STATUSES.contains(active.status)) {
                return active.toSnapshot();
            }
            String status = stringVal(data, "status", "").toLowerCase(Locale.ROOT);
            active.error = null;
            if (!Set.of("wait", "pending", "scaned_but_redirect").contains(status)) {
                active.verifyCode = null;
            }
            switch (status) {
                case "confirmed" -> {
                    String token = stringVal(data, "bot_token", "");
                    if (token.isEmpty()) {
                        active.status = "failed";
                        active.error = "invalid_response";
                    } else {
                        java.util.Map<String, String> credentials = new java.util.LinkedHashMap<>();
                        credentials.put("bot_token", token);
                        String botId = stringVal(data, "ilink_bot_id", "");
                        if (!botId.isEmpty()) {
                            credentials.put("ilink_bot_id", botId);
                        }
                        String rawBase = stringVal(data, "baseurl", "");
                        if (!rawBase.isEmpty()) {
                            try {
                                credentials.put("base_url", validateWechatApiOrigin(rawBase));
                            } catch (IllegalArgumentException ex) {
                                active.status = "failed";
                                active.error = "invalid_response";
                                return active.toSnapshot();
                            }
                        } else if (!active.baseUrl.isEmpty()) {
                            credentials.put("base_url", active.baseUrl);
                        }
                        try {
                            active.provider = applyCredentials.apply(credentials);
                            active.status = "confirmed";
                            log.info("WeChat QR login confirmed and channel credentials applied");
                        } catch (Exception ex) {
                            active.status = "failed";
                            throw new WakerException(
                                    ErrorCode.UPSTREAM_ERROR, "Unable to save or start WeChat. Start again.", ex);
                        }
                    }
                }
                case "scaned_but_redirect" -> {
                    String redirectHost = stringVal(data, "redirect_host", "");
                    try {
                        active.baseUrl = validateWechatApiOrigin("https://" + redirectHost);
                        active.status = "scanned";
                    } catch (IllegalArgumentException ex) {
                        active.status = "failed";
                        active.error = "invalid_response";
                        active.verifyCode = null;
                    }
                }
                case "need_verifycode" -> {
                    active.status = "verification_required";
                    if (submittedCode != null) {
                        active.error = "verification_rejected";
                    }
                }
                case "binded_redirect" -> {
                    active.status = "failed";
                    active.error = "already_bound";
                }
                case "verify_code_blocked" -> {
                    active.status = "failed";
                    active.error = "verification_blocked";
                }
                case "expired" -> active.status = "expired";
                case "canceled", "cancelled", "invalid", "failed" -> active.status = "failed";
                case "scanned", "scaned" -> active.status = "scanned";
                case "wait", "pending" -> {
                    if (submittedCode != null) {
                        active.status = "scanned";
                    }
                }
                default -> {
                    active.status = "failed";
                    active.error = "invalid_response";
                }
            }
            log.debug("WeChat QR login poll normalized status={} error={}", active.status, active.error);
            return active.toSnapshot();
        } finally {
            lock.unlock();
        }
    }

    public void cancel(String ownerUserId, String sessionId) {
        lock.lock();
        try {
            requireOwnedSessionLocked(ownerUserId, sessionId);
            currentSession = null;
        } finally {
            lock.unlock();
        }
    }

    private QrSession requireOwnedSessionLocked(String ownerUserId, String sessionId) {
        if (currentSession == null
                || !currentSession.id.equals(sessionId)
                || !currentSession.owner.equals(ownerUserId)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "WeChat QR login session not found. Start again.");
        }
        if (ACTIVE_STATUSES.contains(currentSession.status) && !currentSession.expiresAt.isAfter(Instant.now())) {
            currentSession.status = "expired";
            currentSession.verifyCode = null;
        }
        return currentSession;
    }

    private static String generateSessionId() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String stringVal(Map<String, Object> map, String key, String fallback) {
        if (map == null) {
            return fallback;
        }
        Object v = map.get(key);
        if (v == null) {
            return fallback;
        }
        String s = v.toString().trim();
        return s.isEmpty() ? fallback : s;
    }

    private static final class QrSession {
        final String id;
        final String owner;
        final Instant expiresAt;
        String baseUrl;
        String status = "pending";
        String qrcode = "";
        String qrcodeContent = "";
        Map<String, Object> provider;
        String error;
        String verifyCode;

        QrSession(String id, String owner, String baseUrl, Instant expiresAt) {
            this.id = id;
            this.owner = owner;
            this.baseUrl = baseUrl;
            this.expiresAt = expiresAt;
        }

        QrLoginSnapshot toSnapshot() {
            long remaining =
                    Math.max(0L, Duration.between(Instant.now(), expiresAt).getSeconds());
            return new QrLoginSnapshot(id, status, qrcodeContent, (int) remaining, provider, error);
        }
    }

    public record QrLoginSnapshot(
            String id,
            String status,
            String qrcodeContent,
            int expiresIn,
            Map<String, Object> provider,
            String error) {}
}
