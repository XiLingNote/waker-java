package com.waker.server.dws;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.sandbox.DwsUserProfileEnvProvider;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.dws.DwsAutoReplyLogRecord;
import com.waker.storage.dws.DwsAutoReplySettingsRecord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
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
 * Self-service REST endpoints ({@code /api/dws/*}) allowing each authenticated employee to:
 * <ul>
 *   <li>Inspect & initialize their isolated {@code DWS_CONFIG_DIR}</li>
 *   <li>Connect their personal DingTalk account via OAuth device flow ({@code dws auth login --device})</li>
 *   <li>Configure personal DingTalk message takeover & auto-reply / draft-approval rules</li>
 *   <li>Review, confirm-send, or discard AI-generated reply drafts</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/dws")
public final class DwsProfileController {

    private final DwsUserProfileEnvProvider envProvider;
    private final DwsDeviceLoginManager loginManager;
    private final DwsPersonalAssistantService assistantService;

    public DwsProfileController(
            ObjectProvider<DwsUserProfileEnvProvider> envProvider,
            ObjectProvider<DwsDeviceLoginManager> loginManager,
            ObjectProvider<DwsPersonalAssistantService> assistantService) {
        this.envProvider = envProvider.getIfAvailable();
        this.loginManager = loginManager.getIfAvailable();
        this.assistantService = assistantService.getIfAvailable();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        boolean dwsInstalled = detectDwsBinaryInstalled();
        boolean isolationEnabled = envProvider != null;
        boolean profileDirExists = false;
        boolean profileHasCredentials = false;

        if (envProvider != null && DwsUserProfileEnvProvider.isPersonalUserId(user.userId())) {
            Path userDir = envProvider.peekUserConfigDir(user.userId());
            profileDirExists = Files.isDirectory(userDir);
            profileHasCredentials = hasAnyProfileFiles(userDir);
        }

        DwsDeviceLoginManager.AuthStatusSnapshot auth = (loginManager != null && profileHasCredentials)
                ? loginManager.queryAuthStatus(user.userId())
                : new DwsDeviceLoginManager.AuthStatusSnapshot(false, false, "", "", "", "尚未授权登录");

        DwsPersonalAssistantService.RuntimeState runtime = assistantService != null
                ? assistantService.getRuntimeState(user.userId())
                : new DwsPersonalAssistantService.RuntimeState(false, "stopped", List.of(), "");
        long pendingDrafts = assistantService != null ? assistantService.countPendingDrafts(user.userId()) : 0L;

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("user_id", user.userId());
        resp.put("dws_installed", dwsInstalled);
        resp.put("isolation_enabled", isolationEnabled);
        resp.put("profile_initialized", profileDirExists);
        resp.put("credentials_present", profileHasCredentials);
        resp.put("authenticated", auth.authenticated());
        resp.put("token_valid", auth.tokenValid());
        resp.put("profile", auth.profile());
        resp.put("account_name", auth.accountName());
        resp.put("org_name", auth.orgName());
        resp.put("auth_message", auth.message());
        resp.put("listener_running", runtime.running());
        resp.put("listener_state", runtime.state());
        resp.put("active_kinds", runtime.activeKinds());
        resp.put("listener_error", runtime.lastError());
        resp.put("pending_drafts", pendingDrafts);
        resp.put("hitl_write_guard_enabled", true);
        resp.put("login_instruction", "点击「扫码/设备码授权登录」即可在隔离环境完成个人钉钉授权，开启消息接管与自动回复。所有 dws 写/发送/删除命令均受 HITL 护栏保护。");
        return resp;
    }

    @PostMapping("/profile/init")
    public Map<String, Object> initializeProfile() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (envProvider == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS profile isolation provider is unavailable");
        }
        Path userDir = envProvider.resolveUserConfigDir(user.userId());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("user_id", user.userId());
        resp.put("profile_initialized", Files.isDirectory(userDir));
        resp.put("credentials_present", hasAnyProfileFiles(userDir));
        resp.put("status", "initialized");
        return resp;
    }

    @PostMapping("/auth/device/start")
    public Map<String, Object> startDeviceLogin(@RequestBody(required = false) StartDeviceLoginRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (loginManager == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS device login manager is unavailable");
        }
        boolean intl = request != null && Boolean.TRUE.equals(request.intl());
        DwsDeviceLoginManager.LoginSnapshot snap = loginManager.startLogin(user.userId(), intl);
        return toLoginResponse(snap);
    }

    @GetMapping("/auth/device/{sessionId}")
    public Map<String, Object> pollDeviceLogin(@PathVariable("sessionId") String sessionId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (loginManager == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS device login manager is unavailable");
        }
        return toLoginResponse(loginManager.pollLogin(user.userId(), sessionId));
    }

    @DeleteMapping("/auth/device/{sessionId}")
    public Map<String, Object> cancelDeviceLogin(@PathVariable("sessionId") String sessionId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (loginManager == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS device login manager is unavailable");
        }
        return toLoginResponse(loginManager.cancelLogin(user.userId(), sessionId));
    }

    @PostMapping("/auth/logout")
    public Map<String, Object> logout() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService != null) {
            assistantService.stopForUser(user.userId());
            DwsAutoReplySettingsRecord current = assistantService.getSettings(user.userId());
            if (current.enabled()) {
                assistantService.updateSettings(
                        user.userId(),
                        new DwsAutoReplySettingsRecord(
                                user.userId(),
                                false,
                                current.mode(),
                                current.scope(),
                                current.employeeId(),
                                current.customInstructions(),
                                current.excludedSenders(),
                                current.maxRepliesPerHour(),
                                current.conversationCooldownSeconds(),
                                current.watchChatIds(),
                                current.forwardToUser(),
                                current.version(),
                                current.createdAt(),
                                Instant.now()));
            }
        }
        boolean ok = loginManager != null && loginManager.logout(user.userId());
        return Map.of("success", ok, "status", ok ? "logged_out" : "noop");
    }

    @GetMapping("/auto-reply/settings")
    public Map<String, Object> getAutoReplySettings() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS personal assistant service is unavailable");
        }
        DwsAutoReplySettingsRecord settings = assistantService.getSettings(user.userId());
        DwsPersonalAssistantService.RuntimeState runtime = assistantService.getRuntimeState(user.userId());
        return toSettingsResponse(settings, runtime);
    }

    @PutMapping("/auto-reply/settings")
    public Map<String, Object> updateAutoReplySettings(@RequestBody UpdateAutoReplySettingsRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS personal assistant service is unavailable");
        }
        DwsAutoReplySettingsRecord current = assistantService.getSettings(user.userId());
        DwsAutoReplySettingsRecord next = new DwsAutoReplySettingsRecord(
                user.userId(),
                request != null && request.enabled() != null ? request.enabled() : current.enabled(),
                request != null && request.mode() != null ? request.mode() : current.mode(),
                request != null && request.scope() != null ? request.scope() : current.scope(),
                request != null && request.employeeId() != null ? request.employeeId() : current.employeeId(),
                request != null && request.customInstructions() != null
                        ? request.customInstructions()
                        : current.customInstructions(),
                request != null && request.excludedSenders() != null
                        ? request.excludedSenders()
                        : current.excludedSenders(),
                request != null && request.maxRepliesPerHour() != null
                        ? request.maxRepliesPerHour()
                        : current.maxRepliesPerHour(),
                request != null && request.conversationCooldownSeconds() != null
                        ? request.conversationCooldownSeconds()
                        : current.conversationCooldownSeconds(),
                request != null && request.watchChatIds() != null ? request.watchChatIds() : current.watchChatIds(),
                request != null && request.forwardToUser() != null ? request.forwardToUser() : current.forwardToUser(),
                current.version(),
                current.createdAt(),
                Instant.now());
        DwsAutoReplySettingsRecord saved = assistantService.updateSettings(user.userId(), next);
        DwsPersonalAssistantService.RuntimeState runtime = assistantService.getRuntimeState(user.userId());
        return toSettingsResponse(saved, runtime);
    }

    @PostMapping("/auto-reply/start")
    public Map<String, Object> startAssistant() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS personal assistant service is unavailable");
        }
        return toRuntimeDto(assistantService.startForUser(user.userId()));
    }

    @PostMapping("/auto-reply/stop")
    public Map<String, Object> stopAssistant() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS personal assistant service is unavailable");
        }
        return toRuntimeDto(assistantService.stopForUser(user.userId()));
    }

    @GetMapping("/auto-reply/logs")
    public Map<String, Object> listAutoReplyLogs(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", required = false, defaultValue = "30") int limit) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS personal assistant service is unavailable");
        }
        List<Map<String, Object>> items = assistantService.listLogs(user.userId(), status, query, limit).stream()
                .map(DwsProfileController::toLogDto)
                .toList();
        long pendingDrafts = assistantService.countPendingDrafts(user.userId());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("logs", items);
        resp.put("total", items.size());
        resp.put("pending_drafts", pendingDrafts);
        return resp;
    }

    @PostMapping("/auto-reply/logs/{logId}/send")
    public Map<String, Object> sendDraft(
            @PathVariable("logId") String logId, @RequestBody(required = false) SendDraftRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS personal assistant service is unavailable");
        }
        String edited = request == null ? null : request.replyText();
        DwsAutoReplyLogRecord updated = assistantService.sendDraft(user.userId(), logId, edited);
        return toLogDto(updated);
    }

    @PostMapping("/auto-reply/logs/{logId}/discard")
    public Map<String, Object> discardDraft(@PathVariable("logId") String logId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS personal assistant service is unavailable");
        }
        DwsAutoReplyLogRecord updated = assistantService.discardDraft(user.userId(), logId);
        return toLogDto(updated);
    }

    @GetMapping("/chats")
    public Map<String, Object> listChats(@RequestParam(name = "q", required = false) String query) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (assistantService == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "DWS personal assistant service is unavailable");
        }
        DwsPersonalAssistantService.ChatListResult result = assistantService.listChats(user.userId(), query);
        List<Map<String, Object>> chats = result.chats().stream()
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
        resp.put("chats", chats);
        resp.put("total", chats.size());
        resp.put("notice", result.notice());
        return resp;
    }

    private static Map<String, Object> toLoginResponse(DwsDeviceLoginManager.LoginSnapshot snap) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("session_id", snap.sessionId());
        map.put("status", snap.status());
        map.put("verification_url", snap.verificationUrl());
        map.put("user_code", snap.userCode());
        map.put("message", snap.message());
        map.put("expires_at", snap.expiresAt());
        return map;
    }

    private static Map<String, Object> toRuntimeDto(DwsPersonalAssistantService.RuntimeState runtime) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("running", runtime.running());
        map.put("state", runtime.state());
        map.put("active_kinds", runtime.activeKinds());
        map.put("last_error", runtime.lastError());
        return map;
    }

    private static Map<String, Object> toSettingsResponse(
            DwsAutoReplySettingsRecord s, DwsPersonalAssistantService.RuntimeState runtime) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("user_id", s.userId());
        map.put("enabled", s.enabled());
        map.put("mode", s.mode());
        map.put("scope", s.scope());
        map.put("employee_id", s.employeeId());
        map.put("custom_instructions", s.customInstructions());
        map.put("excluded_senders", s.excludedSenders());
        map.put("max_replies_per_hour", s.maxRepliesPerHour());
        map.put("conversation_cooldown_seconds", s.conversationCooldownSeconds());
        map.put("watch_chat_ids", s.watchChatIds());
        map.put("forward_to_user", s.forwardToUser());
        map.put("version", s.version());
        map.put("updated_at", s.updatedAt());
        map.put("listener_running", runtime.running());
        map.put("listener_state", runtime.state());
        map.put("active_kinds", runtime.activeKinds());
        map.put("listener_error", runtime.lastError());
        return map;
    }

    private static Map<String, Object> toLogDto(DwsAutoReplyLogRecord r) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", r.id());
        map.put("event_key", r.eventKey());
        map.put("listen_kind", r.listenKind());
        map.put("conversation_id", r.conversationId());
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

    static boolean detectDwsBinaryInstalled() {
        return DwsCliExecutor.ProcessDwsCliExecutor.resolveDwsBinary().isPresent();
    }

    private static boolean hasAnyProfileFiles(Path userDir) {
        if (userDir == null || !Files.isDirectory(userDir)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(userDir)) {
            return entries.findAny().isPresent();
        } catch (IOException ex) {
            return false;
        }
    }

    public record StartDeviceLoginRequest(Boolean intl) {}

    public record SendDraftRequest(@JsonProperty("reply_text") @JsonAlias("replyText") String replyText) {}

    public record UpdateAutoReplySettingsRequest(
            Boolean enabled,
            String mode,
            String scope,
            @JsonProperty("employee_id") @JsonAlias("employeeId") String employeeId,
            @JsonProperty("custom_instructions") @JsonAlias("customInstructions") String customInstructions,
            @JsonProperty("excluded_senders") @JsonAlias("excludedSenders") List<String> excludedSenders,
            @JsonProperty("max_replies_per_hour") @JsonAlias("maxRepliesPerHour") Integer maxRepliesPerHour,
            @JsonProperty("conversation_cooldown_seconds") @JsonAlias("conversationCooldownSeconds")
                    Integer conversationCooldownSeconds,
            @JsonProperty("watch_chat_ids") @JsonAlias("watchChatIds") String watchChatIds,
            @JsonProperty("forward_to_user") @JsonAlias("forwardToUser") String forwardToUser) {}
}
