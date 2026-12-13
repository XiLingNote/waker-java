package com.waker.server.lark;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.lark.LarkAutoReplyLogRecord;
import com.waker.storage.lark.LarkAutoReplySettingsRecord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Self-service REST endpoints ({@code /api/lark/*}) allowing each authenticated employee to:
 * <ul>
 *   <li>Inspect, initialize, or clear their isolated {@code lark-cli} profile directory</li>
 *   <li>Connect their personal Feishu/Lark account via OAuth ({@code lark-cli auth login --recommend})</li>
 *   <li>Configure personal Feishu message polling & 3-tier auto-reply / draft-approval rules</li>
 *   <li>Review, confirm-send, or discard AI-generated reply drafts</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/lark")
public final class LarkProfileController {

    private final LarkCliExecutor cliExecutor;
    private final LarkAuthManager authManager;
    private final LarkPersonalAssistantService assistantService;

    public LarkProfileController(
            ObjectProvider<LarkCliExecutor> cliExecutor,
            ObjectProvider<LarkAuthManager> authManager,
            ObjectProvider<LarkPersonalAssistantService> assistantService) {
        this.cliExecutor = cliExecutor.getIfAvailable();
        this.authManager = authManager.getIfAvailable();
        this.assistantService = assistantService.getIfAvailable();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        boolean larkInstalled = cliExecutor != null && cliExecutor.detectBinaryInstalled();
        boolean feishuAppConfigured = cliExecutor != null && cliExecutor.isFeishuAppConfigured();
        boolean isolationEnabled = cliExecutor != null;
        boolean profileDirExists = false;
        boolean profileHasCredentials = false;
        boolean profileAppConfigured = false;
        String profileAppId = "";

        if (cliExecutor != null && LarkCliExecutor.ProcessLarkCliExecutor.isPersonalUserId(user.userId())) {
            Path userDir = cliExecutor.peekUserProfileDir(user.userId());
            profileDirExists = Files.isDirectory(userDir);
            profileHasCredentials = cliExecutor.hasProfileFiles(user.userId());
            profileAppId = cliExecutor.getProfileConfiguredAppId(user.userId());
            profileAppConfigured = cliExecutor.isProfileAppConfigured(user.userId()) || !profileAppId.isEmpty();
        }

        LarkAuthManager.AuthStatusSnapshot auth = (authManager != null && larkInstalled && profileHasCredentials)
                ? authManager.queryAuthStatus(user.userId())
                : new LarkAuthManager.AuthStatusSnapshot(false, false, "", "", "", "尚未授权登录");

        if (assistantService != null
                && auth.userOpenId() != null
                && !auth.userOpenId().isBlank()) {
            assistantService.registerSelfOpenId(user.userId(), auth.userOpenId());
        }

        LarkPersonalAssistantService.RuntimeState runtime = assistantService != null
                ? assistantService.getRuntimeState(user.userId())
                : new LarkPersonalAssistantService.RuntimeState(
                        false,
                        "stopped",
                        List.of(),
                        LarkAutoReplySettingsRecord.DEFAULT_POLL_INTERVAL_SECONDS,
                        null,
                        "");
        long pendingDrafts = assistantService != null ? assistantService.countPendingDrafts(user.userId()) : 0L;

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("user_id", user.userId());
        resp.put("lark_installed", larkInstalled);
        resp.put("feishu_app_configured", feishuAppConfigured);
        resp.put("profile_app_configured", profileAppConfigured);
        resp.put("profile_app_id", profileAppId);
        resp.put("isolation_enabled", isolationEnabled);
        resp.put("profile_initialized", profileDirExists);
        resp.put("credentials_present", profileHasCredentials);
        resp.put("authenticated", auth.authenticated());
        resp.put("token_valid", auth.tokenValid());
        resp.put("account_name", auth.accountName());
        resp.put("org_name", auth.orgName());
        resp.put("user_open_id", auth.userOpenId());
        resp.put("auth_message", auth.message());
        resp.put("runtime", toRuntimeDto(runtime));
        resp.put("listener_running", runtime.running());
        resp.put("listener_state", runtime.state());
        resp.put("listener_error", runtime.lastError());
        resp.put("pending_drafts", pendingDrafts);
        resp.put("login_instruction", "点击「发起飞书授权登录」即可在隔离目录完成个人飞书 OAuth 授权（自动复用飞书渠道 App 配置），支持草稿审批、白名单自动回复与全自动回复三档策略。");
        return resp;
    }

    @PostMapping("/profile/init")
    public Map<String, Object> initializeProfile() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (cliExecutor == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark CLI executor is unavailable");
        }
        Path userDir = cliExecutor.resolveUserProfileDir(user.userId());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("user_id", user.userId());
        resp.put("profile_initialized", Files.isDirectory(userDir));
        resp.put("credentials_present", cliExecutor.hasProfileFiles(user.userId()));
        resp.put("feishu_app_configured", cliExecutor.isFeishuAppConfigured());
        resp.put("status", "initialized");
        return resp;
    }

    @DeleteMapping("/profile")
    public Map<String, Object> clearProfile() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService != null) {
            assistantService.stopForUser(user.userId());
        }
        boolean cleared = authManager != null && authManager.clearProfile(user.userId());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("user_id", user.userId());
        resp.put("cleared", cleared);
        resp.put("status", cleared ? "cleared" : "noop");
        return resp;
    }

    @PostMapping("/config/init-new")
    public Map<String, Object> startConfigInitNew() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (authManager == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark auth manager is unavailable");
        }
        return toLoginResponse(authManager.startConfigInitNew(user.userId()));
    }

    @PostMapping("/auth/start")
    public Map<String, Object> startAuthLogin() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (authManager == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark auth manager is unavailable");
        }
        return toLoginResponse(authManager.startLogin(user.userId()));
    }

    @GetMapping("/auth/sessions/{loginId}")
    public Map<String, Object> getAuthSession(@PathVariable("loginId") String loginId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (authManager == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark auth manager is unavailable");
        }
        return toLoginResponse(authManager.getSession(user.userId(), loginId));
    }

    @DeleteMapping("/auth/sessions/{loginId}")
    public Map<String, Object> cancelAuthSession(@PathVariable("loginId") String loginId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (authManager == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark auth manager is unavailable");
        }
        return toLoginResponse(authManager.cancelSession(user.userId(), loginId));
    }

    @GetMapping("/assistant/settings")
    public Map<String, Object> getSettings() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        LarkAutoReplySettingsRecord settings = assistantService.getSettings(user.userId());
        LarkPersonalAssistantService.RuntimeState runtime = assistantService.getRuntimeState(user.userId());
        return toSettingsResponse(settings, runtime);
    }

    @PutMapping("/assistant/settings")
    public Map<String, Object> updateSettings(@RequestBody UpdateSettingsRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        LarkAutoReplySettingsRecord current = assistantService.getSettings(user.userId());
        LarkAutoReplySettingsRecord next = new LarkAutoReplySettingsRecord(
                user.userId(),
                request != null && request.enabled() != null ? request.enabled() : current.enabled(),
                request != null && request.mode() != null ? request.mode() : current.mode(),
                request != null && request.employeeId() != null ? request.employeeId() : current.employeeId(),
                request != null && request.watchChatIds() != null ? request.watchChatIds() : current.watchChatIds(),
                request != null && request.pollIntervalSeconds() != null
                        ? request.pollIntervalSeconds()
                        : current.pollIntervalSeconds(),
                request != null && request.allowedChatIds() != null
                        ? request.allowedChatIds()
                        : current.allowedChatIds(),
                request != null && request.allowedSenderIds() != null
                        ? request.allowedSenderIds()
                        : current.allowedSenderIds(),
                request != null && request.excludedSenders() != null
                        ? request.excludedSenders()
                        : current.excludedSenders(),
                request != null && request.customPrompt() != null ? request.customPrompt() : current.customPrompt(),
                request != null && request.replySuffix() != null ? request.replySuffix() : current.replySuffix(),
                request != null && request.maxDailyReplies() != null
                        ? request.maxDailyReplies()
                        : current.maxDailyReplies(),
                request != null && request.conversationCooldownSeconds() != null
                        ? request.conversationCooldownSeconds()
                        : current.conversationCooldownSeconds(),
                current.version(),
                current.createdAt(),
                Instant.now());
        LarkAutoReplySettingsRecord saved = assistantService.updateSettings(user.userId(), next);
        LarkPersonalAssistantService.RuntimeState runtime = assistantService.getRuntimeState(user.userId());
        return toSettingsResponse(saved, runtime);
    }

    @GetMapping("/assistant/runtime")
    public Map<String, Object> getRuntime() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        return toRuntimeDto(assistantService.getRuntimeState(user.userId()));
    }

    @PostMapping("/assistant/start")
    public Map<String, Object> startAssistant() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        return toRuntimeDto(assistantService.startForUser(user.userId()));
    }

    @PostMapping("/assistant/stop")
    public Map<String, Object> stopAssistant() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        return toRuntimeDto(assistantService.stopForUser(user.userId()));
    }

    @GetMapping("/assistant/logs")
    public Map<String, Object> listLogs(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", required = false, defaultValue = "30") int limit) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        List<Map<String, Object>> items = assistantService.listLogs(user.userId(), status, query, limit).stream()
                .map(LarkProfileController::toLogDto)
                .toList();
        long pendingDrafts = assistantService.countPendingDrafts(user.userId());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("logs", items);
        resp.put("total", items.size());
        resp.put("pending_drafts", pendingDrafts);
        return resp;
    }

    @PostMapping("/assistant/logs/{logId}/send")
    public Map<String, Object> sendDraft(
            @PathVariable("logId") String logId, @RequestBody(required = false) SendDraftRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        String edited = request == null ? null : request.replyText();
        LarkAutoReplyLogRecord updated = assistantService.sendDraft(user.userId(), logId, edited);
        return toLogDto(updated);
    }

    @PostMapping("/assistant/logs/{logId}/discard")
    public Map<String, Object> discardDraft(@PathVariable("logId") String logId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        LarkAutoReplyLogRecord updated = assistantService.discardDraft(user.userId(), logId);
        return toLogDto(updated);
    }

    @GetMapping("/chats")
    public Map<String, Object> listChats(@RequestParam(name = "q", required = false) String query) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Lark personal assistant service is unavailable");
        }
        LarkPersonalAssistantService.ChatListResult result = assistantService.listChats(user.userId(), query);
        List<Map<String, Object>> items = result.chats().stream()
                .map(c -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("chat_id", c.chatId());
                    m.put("name", c.name());
                    m.put("chat_mode", c.chatMode());
                    m.put("description", c.description());
                    return m;
                })
                .toList();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("chats", items);
        resp.put("total", items.size());
        resp.put("notice", result.notice());
        return resp;
    }

    private static Map<String, Object> toLoginResponse(LarkAuthManager.LoginSnapshot snap) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("login_id", snap.loginId());
        map.put("session_id", snap.loginId());
        map.put("kind", snap.kind());
        map.put("status", snap.status());
        map.put("verification_url", snap.verificationUrl());
        map.put("user_code", snap.userCode());
        map.put("message", snap.message());
        map.put("expires_at", snap.expiresAt());
        return map;
    }

    private static Map<String, Object> toRuntimeDto(LarkPersonalAssistantService.RuntimeState runtime) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("running", runtime.running());
        map.put("state", runtime.state());
        map.put("watched_chats", runtime.watchedChats());
        map.put("poll_interval_seconds", runtime.pollIntervalSeconds());
        map.put("last_poll_at", runtime.lastPollAt());
        map.put("last_error", runtime.lastError());
        return map;
    }

    private static Map<String, Object> toSettingsResponse(
            LarkAutoReplySettingsRecord s, LarkPersonalAssistantService.RuntimeState runtime) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("user_id", s.userId());
        map.put("enabled", s.enabled());
        map.put("mode", s.mode());
        map.put("employee_id", s.employeeId());
        map.put("watch_chat_ids", s.watchChatIds());
        map.put("poll_interval_seconds", s.pollIntervalSeconds());
        map.put("allowed_chat_ids", s.allowedChatIds());
        map.put("allowed_sender_ids", s.allowedSenderIds());
        map.put("excluded_senders", s.excludedSenders());
        map.put("custom_prompt", s.customPrompt());
        map.put("reply_suffix", s.replySuffix());
        map.put("max_daily_replies", s.maxDailyReplies());
        map.put("conversation_cooldown_seconds", s.conversationCooldownSeconds());
        map.put("version", s.version());
        map.put("updated_at", s.updatedAt());
        map.put("runtime", toRuntimeDto(runtime));
        map.put("listener_running", runtime.running());
        map.put("listener_state", runtime.state());
        map.put("listener_error", runtime.lastError());
        return map;
    }

    private static Map<String, Object> toLogDto(LarkAutoReplyLogRecord r) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", r.id());
        map.put("event_key", r.eventKey());
        map.put("chat_id", r.chatId());
        map.put("message_id", r.messageId());
        map.put("sender_open_id", r.senderOpenId());
        map.put("sender_name", r.senderName());
        map.put("incoming_text", r.incomingText());
        map.put("reply_text", r.replyText());
        map.put("status", r.status());
        map.put("detail", r.detail());
        map.put("created_at", r.createdAt());
        map.put("updated_at", r.updatedAt());
        return map;
    }

    public record SendDraftRequest(
            @JsonProperty("reply_text") @JsonAlias({"replyText", "edited_reply", "editedReply"}) String replyText) {}

    public record UpdateSettingsRequest(
            Boolean enabled,
            String mode,
            @JsonProperty("employee_id") @JsonAlias("employeeId") String employeeId,
            @JsonProperty("watch_chat_ids") @JsonAlias("watchChatIds") String watchChatIds,
            @JsonProperty("poll_interval_seconds") @JsonAlias("pollIntervalSeconds") Integer pollIntervalSeconds,
            @JsonProperty("allowed_chat_ids") @JsonAlias("allowedChatIds") String allowedChatIds,
            @JsonProperty("allowed_sender_ids") @JsonAlias("allowedSenderIds") String allowedSenderIds,
            @JsonProperty("excluded_senders") @JsonAlias("excludedSenders") List<String> excludedSenders,
            @JsonProperty("custom_prompt") @JsonAlias({"customPrompt", "custom_instructions"}) String customPrompt,
            @JsonProperty("reply_suffix") @JsonAlias("replySuffix") String replySuffix,
            @JsonProperty("max_daily_replies") @JsonAlias("maxDailyReplies") Integer maxDailyReplies,
            @JsonProperty("conversation_cooldown_seconds") @JsonAlias("conversationCooldownSeconds")
                    Integer conversationCooldownSeconds) {}
}
