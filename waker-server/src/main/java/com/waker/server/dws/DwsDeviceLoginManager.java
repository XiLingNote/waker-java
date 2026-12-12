package com.waker.server.dws;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages per-employee headless OAuth Device Authorization Flow sessions for {@code dws auth login --device},
 * auth status inspection, and logout without ever logging or returning tokens/secrets.
 */
public final class DwsDeviceLoginManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DwsDeviceLoginManager.class);
    private static final Duration SESSION_TTL = Duration.ofMinutes(5);
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+");
    private static final Pattern USER_CODE_PATTERN =
            Pattern.compile("(?:user[_\\s-]?code|验证码|授权码)[\\s:=：\"']+([A-Za-z0-9-]{4,24})", Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_DASH_PATTERN = Pattern.compile("\\b([A-Z0-9]{4}-[A-Z0-9]{4})\\b");

    private final DwsCliExecutor cliExecutor;
    private final ConcurrentHashMap<String, LoginSession> sessionsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> activeSessionIdByUser = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    public DwsDeviceLoginManager(DwsCliExecutor cliExecutor) {
        this.cliExecutor = Objects.requireNonNull(cliExecutor, "cliExecutor must not be null");
    }

    public LoginSnapshot startLogin(String userId, boolean intl) {
        if (userId == null || userId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "userId must not be blank");
        }
        String uid = userId.trim();
        lock.lock();
        try {
            cancelExistingForUserLocked(uid);
            List<String> args = new ArrayList<>();
            args.add("auth");
            args.add("login");
            args.add("--device");
            args.add("--recommend");
            args.add("--no-browser");
            if (intl) {
                args.add("--intl");
            }
            args.add("--format");
            args.add("json");

            Process process = cliExecutor.startLongRunning(uid, args);
            String sessionId =
                    "dwsl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            Instant now = Instant.now();
            LoginSession session = new LoginSession(sessionId, uid, process, now, now.plus(SESSION_TTL));
            sessionsById.put(sessionId, session);
            activeSessionIdByUser.put(uid, sessionId);
            spawnMonitors(session);
            // Briefly yield so fast CLI output (verification URL + user code) is captured before first response
            awaitInitialPrompt(session, 1500);
            return session.snapshot();
        } finally {
            lock.unlock();
        }
    }

    public LoginSnapshot pollLogin(String userId, String sessionId) {
        LoginSession session = requireOwnedSession(userId, sessionId);
        if (session.isTerminal()) {
            return session.snapshot();
        }
        if (Instant.now().isAfter(session.expiresAt)) {
            session.markTerminal("expired", "设备码登录已超时，请重新发起登录");
            terminateGracefully(session.process);
        }
        return session.snapshot();
    }

    public LoginSnapshot cancelLogin(String userId, String sessionId) {
        LoginSession session = requireOwnedSession(userId, sessionId);
        session.markTerminal("cancelled", "已取消登录");
        terminateGracefully(session.process);
        activeSessionIdByUser.remove(session.userId, session.sessionId);
        return session.snapshot();
    }

    public AuthStatusSnapshot queryAuthStatus(String userId) {
        if (!cliExecutor.isAvailable()) {
            return new AuthStatusSnapshot(false, false, "", "", "", "dws CLI 未安装");
        }
        try {
            DwsCliExecutor.CommandOutcome outcome =
                    cliExecutor.exec(userId, List.of("auth", "status", "--format", "json"), Duration.ofSeconds(15));
            return parseAuthStatusOutput(outcome);
        } catch (Exception ex) {
            log.debug("Failed to query dws auth status for userId={}: {}", userId, ex.getMessage());
            return new AuthStatusSnapshot(false, false, "", "", "", "尚未登录或状态查询失败");
        }
    }

    public boolean logout(String userId) {
        lock.lock();
        try {
            cancelExistingForUserLocked(userId);
        } finally {
            lock.unlock();
        }
        if (!cliExecutor.isAvailable()) {
            return false;
        }
        DwsCliExecutor.CommandOutcome outcome =
                cliExecutor.exec(userId, List.of("auth", "logout", "--format", "json"), Duration.ofSeconds(15));
        return outcome.isSuccess();
    }

    @Override
    public void close() {
        for (LoginSession session : List.copyOf(sessionsById.values())) {
            terminateGracefully(session.process);
        }
        sessionsById.clear();
        activeSessionIdByUser.clear();
    }

    private LoginSession requireOwnedSession(String userId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "sessionId must not be blank");
        }
        LoginSession session = sessionsById.get(sessionId.trim());
        if (session == null) {
            throw new WakerException(ErrorCode.NOT_FOUND, "DWS 登录会话不存在或已过期: " + sessionId);
        }
        if (!Objects.equals(userId, session.userId)) {
            throw new WakerException(ErrorCode.FORBIDDEN, "无权访问他人的 DWS 登录会话");
        }
        return session;
    }

    private void cancelExistingForUserLocked(String userId) {
        String existingId = activeSessionIdByUser.remove(userId);
        if (existingId != null) {
            LoginSession existing = sessionsById.get(existingId);
            if (existing != null && !existing.isTerminal()) {
                existing.markTerminal("cancelled", "已由新的登录请求替代");
                terminateGracefully(existing.process);
            }
        }
    }

    private void spawnMonitors(LoginSession session) {
        Thread.startVirtualThread(() -> consumeStream(session.process.getInputStream(), session));
        Thread.startVirtualThread(() -> consumeStream(session.process.getErrorStream(), session));
        Thread.startVirtualThread(() -> {
            try {
                boolean finished = session.process.waitFor(SESSION_TTL.toMillis(), TimeUnit.MILLISECONDS);
                if (!finished) {
                    terminateGracefully(session.process);
                    session.markTerminal("expired", "设备码登录已超时，请重新发起");
                } else if (!session.isTerminal()) {
                    int code = session.process.exitValue();
                    if (code == 0) {
                        session.markTerminal("completed", "钉钉 DWS 授权成功");
                    } else {
                        session.markTerminal("failed", "钉钉授权未完成（退出码 " + code + "）");
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                terminateGracefully(session.process);
                session.markTerminal("cancelled", "登录监听已中断");
            } finally {
                activeSessionIdByUser.remove(session.userId, session.sessionId);
            }
        });
    }

    private static void consumeStream(InputStream stream, LoginSession session) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                parsePromptLine(line, session);
            }
        } catch (IOException ignored) {
            // Closed on process termination
        }
    }

    static void parsePromptLine(String line, LoginSession session) {
        if (line == null || line.isBlank()) {
            return;
        }
        String trimmed = line.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                JsonNode node = JsonUtils.mapper().readTree(trimmed);
                String url = firstText(
                        node, "verification_uri_complete", "verification_uri", "verificationUrl", "auth_url", "url");
                String code = firstText(node, "user_code", "userCode", "code");
                if (!url.isEmpty() || !code.isEmpty()) {
                    session.updatePrompt(url, code);
                    return;
                }
                if (node.path("authenticated").asBoolean(false)
                        || node.path("success").asBoolean(false)) {
                    session.markTerminal("completed", "钉钉 DWS 授权成功");
                    return;
                }
            } catch (Exception ignored) {
                // Fall through to text parsing
            }
        }
        String foundUrl = "";
        Matcher urlMatcher = URL_PATTERN.matcher(trimmed);
        if (urlMatcher.find()) {
            foundUrl = urlMatcher.group();
        }
        String foundCode = "";
        Matcher codeMatcher = USER_CODE_PATTERN.matcher(trimmed);
        if (codeMatcher.find()) {
            foundCode = codeMatcher.group(1);
        } else {
            Matcher dashMatcher = CODE_DASH_PATTERN.matcher(trimmed);
            if (dashMatcher.find()) {
                foundCode = dashMatcher.group(1);
            }
        }
        if (!foundUrl.isEmpty() || !foundCode.isEmpty()) {
            session.updatePrompt(foundUrl, foundCode);
        }
    }

    static AuthStatusSnapshot parseAuthStatusOutput(DwsCliExecutor.CommandOutcome outcome) {
        if (outcome == null) {
            return new AuthStatusSnapshot(false, false, "", "", "", "无响应");
        }
        String raw = outcome.stdout() == null ? "" : outcome.stdout().trim();
        Optional<JsonNode> jsonOpt = extractLastJsonObject(raw);
        if (jsonOpt.isPresent()) {
            JsonNode root = jsonOpt.get();
            JsonNode data = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
            boolean authenticated = data.path("authenticated").asBoolean(false)
                    || data.path("logged_in").asBoolean(false)
                    || data.path("loggedIn").asBoolean(false);
            boolean tokenValid = data.path("token_valid").asBoolean(authenticated)
                    || data.path("tokenValid").asBoolean(authenticated);
            String profile = firstText(data, "profile", "current_profile", "currentProfile");
            String accountName = firstText(data, "user_name", "userName", "nick", "name", "user_id", "userId");
            String orgName = firstText(data, "corp_name", "corpName", "org_name", "orgName", "corp_id", "corpId");
            String msg = authenticated ? "已授权登录" : firstText(data, "message", "hint");
            return new AuthStatusSnapshot(authenticated, tokenValid, profile, accountName, orgName, msg);
        }
        return new AuthStatusSnapshot(false, false, "", "", "", outcome.isSuccess() ? "未登录" : "未登录或凭证已失效");
    }

    private static Optional<JsonNode> extractLastJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(JsonUtils.mapper().readTree(raw));
        } catch (Exception ignored) {
            String[] lines = raw.split("\\R");
            for (int i = lines.length - 1; i >= 0; i--) {
                String l = lines[i].trim();
                if (l.startsWith("{") && l.endsWith("}")) {
                    try {
                        return Optional.of(JsonUtils.mapper().readTree(l));
                    } catch (Exception ignoredLine) {
                        // continue
                    }
                }
            }
            return Optional.empty();
        }
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) {
            return "";
        }
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val != null && val.isTextual() && !val.asText().isBlank()) {
                return val.asText().trim();
            }
        }
        return "";
    }

    private static void awaitInitialPrompt(LoginSession session, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline && !session.hasPromptOrTerminal()) {
            try {
                Thread.sleep(60);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void terminateGracefully(Process process) {
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    public record LoginSnapshot(
            String sessionId,
            String status,
            String verificationUrl,
            String userCode,
            String message,
            Instant expiresAt) {}

    public record AuthStatusSnapshot(
            boolean authenticated,
            boolean tokenValid,
            String profile,
            String accountName,
            String orgName,
            String message) {}

    static final class LoginSession {
        private final String sessionId;
        private final String userId;
        private final Process process;
        private final Instant createdAt;
        private final Instant expiresAt;
        private final ReentrantLock stateLock = new ReentrantLock();
        private String status = "starting";
        private String verificationUrl = "";
        private String userCode = "";
        private String message = "正在获取钉钉设备授权链接...";

        LoginSession(String sessionId, String userId, Process process, Instant createdAt, Instant expiresAt) {
            this.sessionId = sessionId;
            this.userId = userId;
            this.process = process;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }

        void updatePrompt(String url, String code) {
            stateLock.lock();
            try {
                if (isTerminalLocked()) {
                    return;
                }
                if (url != null && !url.isBlank()) {
                    this.verificationUrl = url.trim();
                }
                if (code != null && !code.isBlank()) {
                    this.userCode = code.trim();
                }
                if (!this.verificationUrl.isEmpty() || !this.userCode.isEmpty()) {
                    this.status = "awaiting_user";
                    this.message = "请打开授权链接并在钉钉中确认授权";
                }
            } finally {
                stateLock.unlock();
            }
        }

        void markTerminal(String nextStatus, String nextMessage) {
            stateLock.lock();
            try {
                if (isTerminalLocked()) {
                    return;
                }
                this.status = nextStatus;
                this.message = nextMessage;
            } finally {
                stateLock.unlock();
            }
        }

        boolean hasPromptOrTerminal() {
            stateLock.lock();
            try {
                return isTerminalLocked() || !verificationUrl.isEmpty() || !userCode.isEmpty();
            } finally {
                stateLock.unlock();
            }
        }

        boolean isTerminal() {
            stateLock.lock();
            try {
                return isTerminalLocked();
            } finally {
                stateLock.unlock();
            }
        }

        private boolean isTerminalLocked() {
            return "completed".equals(status)
                    || "failed".equals(status)
                    || "cancelled".equals(status)
                    || "expired".equals(status);
        }

        LoginSnapshot snapshot() {
            stateLock.lock();
            try {
                return new LoginSnapshot(sessionId, status, verificationUrl, userCode, message, expiresAt);
            } finally {
                stateLock.unlock();
            }
        }
    }
}
