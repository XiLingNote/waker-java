package com.waker.server.lark;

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
import java.util.List;
import java.util.Locale;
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
 * Manages per-employee Feishu/Lark OAuth login sessions ({@code lark-cli auth login --recommend}),
 * authentication status inspection ({@code lark-cli auth status}), and isolated profile cleanup.
 */
public final class LarkAuthManager implements AutoCloseable {

    public static final String KIND_AUTH_LOGIN = "auth_login";
    public static final String KIND_CONFIG_INIT_NEW = "config_init_new";

    private static final Logger log = LoggerFactory.getLogger(LarkAuthManager.class);
    private static final Duration SESSION_TTL = Duration.ofMinutes(5);
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+");
    private static final Pattern USER_CODE_PATTERN =
            Pattern.compile("(?:user[_\\s-]?code|验证码|授权码)[\\s:=：\"']+([A-Za-z0-9-]{4,24})", Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_DASH_PATTERN = Pattern.compile("\\b([A-Z0-9]{4}-[A-Z0-9]{4})\\b");
    private static final Pattern KV_ACCOUNT_PATTERN =
            Pattern.compile("(?:user[_\\s]?name|account|user|姓名|账号)[\\s:=：]+([^\\r\\n,]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern KV_TENANT_PATTERN = Pattern.compile(
            "(?:tenant[_\\s]?name|org[_\\s]?name|tenant|组织|租户)[\\s:=：]+([^\\r\\n,]+)", Pattern.CASE_INSENSITIVE);

    private final LarkCliExecutor cliExecutor;
    private final ConcurrentHashMap<String, LoginSession> sessionsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> activeSessionIdByUser = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    public LarkAuthManager(LarkCliExecutor cliExecutor) {
        this.cliExecutor = Objects.requireNonNull(cliExecutor, "cliExecutor must not be null");
    }

    public AuthStatusSnapshot queryAuthStatus(String userId) {
        if (!cliExecutor.detectBinaryInstalled()) {
            return new AuthStatusSnapshot(false, false, "", "", "", "lark-cli 未安装");
        }
        try {
            LarkCliExecutor.CommandOutcome outcome =
                    cliExecutor.runCommand(userId, List.of("auth", "status", "--json"), Duration.ofSeconds(15));
            return parseAuthStatusOutput(outcome);
        } catch (Exception ex) {
            log.debug("Failed to query lark-cli auth status for userId={}: {}", userId, ex.getMessage());
            return new AuthStatusSnapshot(false, false, "", "", "", "尚未登录或状态查询失败");
        }
    }

    public LoginSnapshot startLogin(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "userId must not be blank");
        }
        String uid = userId.trim();
        if (!cliExecutor.detectBinaryInstalled()) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "未检测到 lark-cli 命令行工具，请先安装并配置 WAKER_LARK_BIN");
        }
        // Trigger credential sync from Feishu channel if configured
        cliExecutor.resolveUserProfileDir(uid);
        if (!cliExecutor.isProfileAppConfigured(uid) && !cliExecutor.isFeishuAppConfigured()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "尚未配置飞书应用凭据：请先在「IM 渠道 → 飞书」填写 App ID / App Secret，或点击「浏览器一键新建个人飞书应用」完成初始化");
        }
        lock.lock();
        try {
            cancelExistingForUserLocked(uid);
            List<String> args = List.of("auth", "login", "--recommend", "--json");
            Process process = cliExecutor.startLoginProcess(uid, args);
            String loginId =
                    "lrkl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            Instant now = Instant.now();
            LoginSession session = new LoginSession(
                    loginId, uid, KIND_AUTH_LOGIN, process, now, now.plus(SESSION_TTL), "正在获取飞书 OAuth 授权链接...");
            sessionsById.put(loginId, session);
            activeSessionIdByUser.put(uid, loginId);
            spawnMonitors(session);
            awaitInitialPrompt(session, 2000);
            return session.snapshot();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Starts an interactive browser-assisted {@code lark-cli config init --new} flow for employees who want to
     * create a dedicated personal Feishu app without pre-configuring enterprise channel credentials.
     */
    public LoginSnapshot startConfigInitNew(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "userId must not be blank");
        }
        String uid = userId.trim();
        if (!cliExecutor.detectBinaryInstalled()) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "未检测到 lark-cli 命令行工具，请先安装并配置 WAKER_LARK_BIN");
        }
        lock.lock();
        try {
            cancelExistingForUserLocked(uid);
            List<String> args = List.of("config", "init", "--new", "--brand", "feishu");
            Process process = cliExecutor.startLoginProcess(uid, args);
            String loginId =
                    "lrkc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            Instant now = Instant.now();
            LoginSession session = new LoginSession(
                    loginId, uid, KIND_CONFIG_INIT_NEW, process, now, now.plus(SESSION_TTL), "正在生成飞书应用创建引导链接...");
            sessionsById.put(loginId, session);
            activeSessionIdByUser.put(uid, loginId);
            spawnMonitors(session);
            awaitInitialPrompt(session, 2500);
            return session.snapshot();
        } finally {
            lock.unlock();
        }
    }

    public LoginSnapshot getSession(String userId, String loginId) {
        LoginSession session = requireOwnedSession(userId, loginId);
        if (session.isTerminal()) {
            return session.snapshot();
        }
        if (Instant.now().isAfter(session.expiresAt)) {
            session.markTerminal("expired", "飞书授权登录已超时，请重新发起登录");
            terminateGracefully(session.process);
        }
        return session.snapshot();
    }

    public LoginSnapshot cancelSession(String userId, String loginId) {
        LoginSession session = requireOwnedSession(userId, loginId);
        session.markTerminal("cancelled", "已取消登录");
        terminateGracefully(session.process);
        activeSessionIdByUser.remove(session.userId, session.loginId);
        return session.snapshot();
    }

    public boolean clearProfile(String userId) {
        lock.lock();
        try {
            cancelExistingForUserLocked(userId);
        } finally {
            lock.unlock();
        }
        if (cliExecutor.detectBinaryInstalled() && cliExecutor.hasProfileFiles(userId)) {
            try {
                cliExecutor.runCommand(userId, List.of("auth", "logout"), Duration.ofSeconds(10));
            } catch (Exception ex) {
                log.debug("Ignoring lark-cli auth logout failure during profile cleanup: {}", ex.getMessage());
            }
        }
        return cliExecutor.clearUserProfileDir(userId);
    }

    @Override
    public void close() {
        for (LoginSession session : List.copyOf(sessionsById.values())) {
            terminateGracefully(session.process);
        }
        sessionsById.clear();
        activeSessionIdByUser.clear();
    }

    private LoginSession requireOwnedSession(String userId, String loginId) {
        if (loginId == null || loginId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "loginId must not be blank");
        }
        LoginSession session = sessionsById.get(loginId.trim());
        if (session == null) {
            throw new WakerException(ErrorCode.NOT_FOUND, "飞书登录会话不存在或已过期: " + loginId);
        }
        if (!Objects.equals(userId, session.userId)) {
            throw new WakerException(ErrorCode.FORBIDDEN, "无权访问他人的飞书登录会话");
        }
        return session;
    }

    private void cancelExistingForUserLocked(String userId) {
        if (userId == null) {
            return;
        }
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
        Thread stdoutReader =
                Thread.startVirtualThread(() -> consumeStream(session.process.getInputStream(), session, false));
        Thread stderrReader =
                Thread.startVirtualThread(() -> consumeStream(session.process.getErrorStream(), session, true));
        Thread.startVirtualThread(() -> {
            try {
                boolean finished = session.process.waitFor(SESSION_TTL.toMillis(), TimeUnit.MILLISECONDS);
                if (!finished) {
                    terminateGracefully(session.process);
                    joinQuietly(stdoutReader, 1500);
                    joinQuietly(stderrReader, 1500);
                    log.warn(
                            "Lark CLI {} timed out for userId={} loginId={}",
                            session.kind,
                            session.userId,
                            session.loginId);
                    session.markTerminal("expired", "飞书操作已超时，请重新发起");
                } else {
                    joinQuietly(stdoutReader, 2000);
                    joinQuietly(stderrReader, 2000);
                    int code = session.process.exitValue();
                    analyzeFinalOutputs(session);
                    if (!session.isTerminal()) {
                        if (code == 0) {
                            String okMsg = KIND_CONFIG_INIT_NEW.equals(session.kind)
                                    ? "个人飞书应用初始化成功，请点击「发起飞书 OAuth 授权登录」完成账号授权"
                                    : "个人飞书授权成功";
                            log.info(
                                    "Lark CLI {} completed for userId={} loginId={}",
                                    session.kind,
                                    session.userId,
                                    session.loginId);
                            session.markTerminal("completed", okMsg);
                        } else {
                            String hint = session.lastErrorHint();
                            if (KIND_AUTH_LOGIN.equals(session.kind) && hasFreshValidAuthToken(session)) {
                                String partialMsg = hint.isEmpty()
                                        ? "个人飞书授权成功（部分可选权限未开通，不影响已授权功能使用）"
                                        : "个人飞书授权成功（部分提示：" + hint + "）";
                                log.info(
                                        "Lark CLI {} exited with code {} for userId={} loginId={} but fresh user token is valid; hint={}",
                                        session.kind,
                                        code,
                                        session.userId,
                                        session.loginId,
                                        hint);
                                session.markTerminal("completed", partialMsg);
                            } else {
                                log.warn(
                                        "Lark CLI {} failed for userId={} loginId={} exitCode={} hint={} stderr={}",
                                        session.kind,
                                        session.userId,
                                        session.loginId,
                                        code,
                                        hint,
                                        truncateForLog(session.stderrText(), 600));
                                String errMsg = !hint.isEmpty()
                                        ? "飞书授权未完成（退出码 " + code + "）：" + hint
                                        : "飞书授权未完成（退出码 " + code + "）";
                                session.markTerminal("failed", errMsg);
                            }
                        }
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                terminateGracefully(session.process);
                session.markTerminal("cancelled", "登录监听已中断");
            } finally {
                activeSessionIdByUser.remove(session.userId, session.loginId);
            }
        });
    }

    private boolean hasFreshValidAuthToken(LoginSession session) {
        try {
            LarkCliExecutor.CommandOutcome outcome =
                    cliExecutor.runCommand(session.userId, List.of("auth", "status", "--json"), Duration.ofSeconds(10));
            AuthStatusSnapshot status = parseAuthStatusOutput(outcome);
            if (!status.authenticated() || !status.tokenValid()) {
                return false;
            }
            Optional<Instant> grantedAt = extractTokenGrantedAt(outcome);
            return grantedAt.isPresent() && !grantedAt.get().isBefore(session.createdAt.minusSeconds(10));
        } catch (Exception ex) {
            log.debug("Failed to re-verify lark-cli auth status after non-zero exit: {}", ex.getMessage());
            return false;
        }
    }

    private static void analyzeFinalOutputs(LoginSession session) {
        String stderr = session.stderrText();
        String stdout = session.stdoutText();
        extractErrorHintFromOutput(stderr).ifPresent(session::recordErrorHint);
        if (session.lastErrorHint().isEmpty()) {
            extractErrorHintFromOutput(stdout).ifPresent(session::recordErrorHint);
        }
    }

    static Optional<String> extractErrorHintFromOutput(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        Optional<JsonNode> jsonOpt = extractLastJsonObject(raw);
        if (jsonOpt.isPresent()) {
            JsonNode root = jsonOpt.get();
            JsonNode errNode = root.get("error");
            if (errNode != null && errNode.isObject()) {
                String msg = firstText(errNode, "message", "hint", "subtype", "type");
                if (!msg.isEmpty()) {
                    return Optional.of(truncateForLog(msg, 220));
                }
            }
            if (root.has("ok") && !root.path("ok").asBoolean(true)) {
                String msg = firstText(root, "message", "hint", "error");
                if (!msg.isEmpty()) {
                    return Optional.of(truncateForLog(msg, 220));
                }
            }
        }
        String[] lines = raw.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String trimmed = lines[i].trim();
            if (trimmed.isEmpty() || trimmed.equals("{") || trimmed.equals("}")) {
                continue;
            }
            return Optional.of(truncateForLog(trimmed, 220));
        }
        return Optional.empty();
    }

    private static void joinQuietly(Thread t, long timeoutMs) {
        if (t == null) {
            return;
        }
        try {
            t.join(timeoutMs);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String truncateForLog(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String singleLine = text.replaceAll("\\s+", " ").trim();
        return singleLine.length() > maxLen ? singleLine.substring(0, maxLen) + "..." : singleLine;
    }

    private static void consumeStream(InputStream stream, LoginSession session, boolean isStderr) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                session.appendOutput(isStderr, line);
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
                    session.markTerminal("completed", "个人飞书授权成功");
                    return;
                }
                JsonNode errNode = node.get("error");
                if (errNode != null && errNode.isObject()) {
                    String errMsg = firstText(errNode, "message", "subtype");
                    if (!errMsg.isEmpty()) {
                        session.recordErrorHint(errMsg);
                    }
                }
            } catch (Exception ignored) {
                // Fall through to text parsing
            }
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.contains("not configured") || lower.contains("invalid_client") || lower.contains("does not exist")) {
            session.recordErrorHint(trimmed.length() > 180 ? trimmed.substring(0, 180) : trimmed);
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

    static AuthStatusSnapshot parseAuthStatusOutput(LarkCliExecutor.CommandOutcome outcome) {
        if (outcome == null) {
            return new AuthStatusSnapshot(false, false, "", "", "", "无响应");
        }
        String raw = outcome.stdout() == null ? "" : outcome.stdout().trim();
        Optional<JsonNode> jsonOpt = extractLastJsonObject(raw);
        if (jsonOpt.isPresent()) {
            JsonNode root = jsonOpt.get();
            JsonNode data = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
            JsonNode identities = data.path("identities");
            JsonNode userNode = identities.isObject()
                            && identities.has("user")
                            && identities.get("user").isObject()
                    ? identities.get("user")
                    : null;
            JsonNode primary = userNode != null ? userNode : data;
            JsonNode onBehalfOf =
                    data.has("onBehalfOf") && data.get("onBehalfOf").isObject() ? data.get("onBehalfOf") : null;

            String primaryStatus = firstText(primary, "status", "identity_status");
            String tokenStatus = firstText(primary, "token_status", "tokenStatus");
            boolean authenticated = primary.path("authenticated").asBoolean(false)
                    || primary.path("logged_in").asBoolean(false)
                    || primary.path("loggedIn").asBoolean(false)
                    || (userNode != null && userNode.path("available").asBoolean(false))
                    || "ready".equalsIgnoreCase(primaryStatus)
                    || "authenticated".equalsIgnoreCase(primaryStatus)
                    || "valid".equalsIgnoreCase(tokenStatus)
                    || "ready".equalsIgnoreCase(tokenStatus);
            boolean tokenValid;
            if (!tokenStatus.isEmpty()) {
                tokenValid = "valid".equalsIgnoreCase(tokenStatus) || "ready".equalsIgnoreCase(tokenStatus);
            } else {
                tokenValid = primary.path("token_valid").asBoolean(authenticated)
                        || primary.path("tokenValid").asBoolean(authenticated);
            }
            String accountName = firstText(primary, "user_name", "userName", "name", "en_name", "account_name");
            if (accountName.isEmpty()) {
                accountName = firstText(data, "user_name", "userName", "name", "en_name", "account_name");
            }
            if (accountName.isEmpty() && onBehalfOf != null) {
                accountName = firstText(onBehalfOf, "userName", "user_name", "name");
            }
            String orgName =
                    firstText(primary, "tenant_name", "tenantName", "org_name", "orgName", "tenant_key", "tenantKey");
            if (orgName.isEmpty()) {
                orgName =
                        firstText(data, "tenant_name", "tenantName", "org_name", "orgName", "tenant_key", "tenantKey");
            }
            String userOpenId = firstText(primary, "open_id", "openId", "user_open_id", "userOpenId", "user_id");
            if (userOpenId.isEmpty()) {
                userOpenId = firstText(data, "open_id", "openId", "user_open_id", "userOpenId", "user_id");
            }
            if (userOpenId.isEmpty() && onBehalfOf != null) {
                userOpenId = firstText(onBehalfOf, "openId", "open_id", "user_id");
            }
            String msg = authenticated ? "已授权登录" : firstText(primary, "message", "hint");
            if (msg.isEmpty()) {
                msg = firstText(data, "message", "hint");
            }
            return new AuthStatusSnapshot(authenticated, tokenValid, accountName, orgName, userOpenId, msg);
        }

        // Plain-text fallback for lark-cli auth status
        String lower = raw.toLowerCase(Locale.ROOT);
        boolean looksAuthed = outcome.isSuccess()
                && !raw.isEmpty()
                && !lower.contains("not logged in")
                && !lower.contains("unauthenticated")
                && !lower.contains("未登录")
                && (lower.contains("authenticated")
                        || lower.contains("logged in")
                        || lower.contains("token: valid")
                        || lower.contains("已登录")
                        || lower.contains("user")
                        || lower.contains("open_id"));
        if (looksAuthed) {
            boolean tokenExpired = lower.contains("expired") || lower.contains("invalid") || lower.contains("已过期");
            String accountName = matchGroup1(KV_ACCOUNT_PATTERN, raw);
            String orgName = matchGroup1(KV_TENANT_PATTERN, raw);
            return new AuthStatusSnapshot(true, !tokenExpired, accountName, orgName, "", "已授权登录");
        }
        return new AuthStatusSnapshot(false, false, "", "", "", outcome.isSuccess() ? "未登录" : "未登录或凭证已失效");
    }

    static Optional<Instant> extractTokenGrantedAt(LarkCliExecutor.CommandOutcome outcome) {
        if (outcome == null || outcome.stdout() == null || outcome.stdout().isBlank()) {
            return Optional.empty();
        }
        Optional<JsonNode> jsonOpt = extractLastJsonObject(outcome.stdout().trim());
        if (jsonOpt.isEmpty()) {
            return Optional.empty();
        }
        JsonNode root = jsonOpt.get();
        JsonNode data = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
        JsonNode identities = data.path("identities");
        JsonNode userNode = identities.isObject()
                        && identities.has("user")
                        && identities.get("user").isObject()
                ? identities.get("user")
                : data;
        String grantedAt = firstText(userNode, "grantedAt", "granted_at");
        if (grantedAt.isEmpty()) {
            grantedAt = firstText(data, "grantedAt", "granted_at");
        }
        if (grantedAt.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.parse(grantedAt));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private static String matchGroup1(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    private static Optional<JsonNode> extractLastJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode parsed = JsonUtils.mapper().readTree(raw);
            return parsed != null && parsed.isObject() ? Optional.of(parsed) : Optional.empty();
        } catch (Exception ignored) {
            String[] lines = raw.split("\\R");
            for (int i = lines.length - 1; i >= 0; i--) {
                String l = lines[i].trim();
                if (l.startsWith("{") && l.endsWith("}")) {
                    try {
                        JsonNode parsed = JsonUtils.mapper().readTree(l);
                        if (parsed != null && parsed.isObject()) {
                            return Optional.of(parsed);
                        }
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
            String loginId,
            String kind,
            String status,
            String verificationUrl,
            String userCode,
            String message,
            Instant expiresAt) {}

    public record AuthStatusSnapshot(
            boolean authenticated,
            boolean tokenValid,
            String accountName,
            String orgName,
            String userOpenId,
            String message) {}

    static final class LoginSession {
        private static final int MAX_BUFFER_CHARS = 16 * 1024;
        private final String loginId;
        private final String userId;
        private final String kind;
        private final Process process;
        private final Instant createdAt;
        private final Instant expiresAt;
        private final ReentrantLock stateLock = new ReentrantLock();
        private final StringBuilder stdoutBuf = new StringBuilder();
        private final StringBuilder stderrBuf = new StringBuilder();
        private String status = "starting";
        private String verificationUrl = "";
        private String userCode = "";
        private String message;
        private String errorHint = "";

        LoginSession(String loginId, String userId, Process process, Instant createdAt, Instant expiresAt) {
            this(loginId, userId, KIND_AUTH_LOGIN, process, createdAt, expiresAt, "正在获取飞书 OAuth 授权链接...");
        }

        LoginSession(
                String loginId,
                String userId,
                String kind,
                Process process,
                Instant createdAt,
                Instant expiresAt,
                String initialMessage) {
            this.loginId = loginId;
            this.userId = userId;
            this.kind = (kind == null || kind.isBlank()) ? KIND_AUTH_LOGIN : kind;
            this.process = process;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
            this.message = initialMessage == null ? "正在获取飞书授权链接..." : initialMessage;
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
                    this.message = KIND_CONFIG_INIT_NEW.equals(this.kind) ? "请打开浏览器链接并在飞书中确认创建应用" : "请打开授权链接并在飞书中确认授权";
                }
            } finally {
                stateLock.unlock();
            }
        }

        void appendOutput(boolean isStderr, String line) {
            if (line == null) {
                return;
            }
            stateLock.lock();
            try {
                StringBuilder target = isStderr ? stderrBuf : stdoutBuf;
                if (target.length() < MAX_BUFFER_CHARS) {
                    if (target.length() > 0) {
                        target.append('\n');
                    }
                    int remaining = MAX_BUFFER_CHARS - target.length();
                    target.append(line.length() > remaining ? line.substring(0, remaining) : line);
                }
            } finally {
                stateLock.unlock();
            }
        }

        String stdoutText() {
            stateLock.lock();
            try {
                return stdoutBuf.toString();
            } finally {
                stateLock.unlock();
            }
        }

        String stderrText() {
            stateLock.lock();
            try {
                return stderrBuf.toString();
            } finally {
                stateLock.unlock();
            }
        }

        void recordErrorHint(String hint) {
            if (hint == null || hint.isBlank()) {
                return;
            }
            stateLock.lock();
            try {
                this.errorHint = hint.trim();
            } finally {
                stateLock.unlock();
            }
        }

        String lastErrorHint() {
            stateLock.lock();
            try {
                return errorHint;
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
                return new LoginSnapshot(loginId, kind, status, verificationUrl, userCode, message, expiresAt);
            } finally {
                stateLock.unlock();
            }
        }
    }
}
