package com.waker.server.channel;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for IM channel status, runtime credential management, {@code /connect} binding codes,
 * WeChat QR login, and proactive digest IM dispatching ({@code /api/channels/**}).
 */
@RestController
@RequestMapping("/api/channels")
public final class ChannelController {

    private final ChannelGatewayService gatewayService;

    public ChannelController(ChannelGatewayService gatewayService) {
        this.gatewayService = Objects.requireNonNull(gatewayService, "gatewayService must not be null");
    }

    @GetMapping({"", "/"})
    public Map<String, Object> getChannelsStatus() {
        AuthContext.requireCurrent();
        return gatewayService.getChannelsStatus();
    }

    @PostMapping("/{name}/restart")
    public Map<String, Object> restartChannel(@PathVariable("name") String name) {
        requireAdmin("Admin privileges required to manage channel runtime workers.");
        return gatewayService.restartChannel(name);
    }

    @GetMapping("/providers")
    public Map<String, Object> getProviders() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return gatewayService.listProviders(user.userId());
    }

    @GetMapping("/connections")
    public Map<String, Object> getConnections() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return gatewayService.listConnections(user.userId());
    }

    @DeleteMapping("/connections/{connectionId}")
    public ResponseEntity<Void> disconnectConnection(@PathVariable("connectionId") String connectionId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        gatewayService.disconnectConnection(connectionId, user.userId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{provider}/connect")
    public Map<String, Object> connectProvider(
            @PathVariable("provider") String provider, @RequestBody(required = false) ConnectRequest body) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        String groupName = body == null ? null : body.group_name();
        return gatewayService.createConnectCode(provider, user.userId(), groupName);
    }

    @PostMapping("/{provider}/runtime-config")
    public Map<String, Object> configureRuntime(
            @PathVariable("provider") String provider, @RequestBody RuntimeConfigRequest body) {
        requireAdmin("Admin privileges required to manage channel runtime credentials.");
        Map<String, String> values = body == null || body.values() == null ? Map.of() : body.values();
        return gatewayService.configureRuntime(provider, values);
    }

    @DeleteMapping("/{provider}/runtime-config")
    public Map<String, Object> deleteRuntimeConfig(@PathVariable("provider") String provider) {
        requireAdmin("Admin privileges required to manage channel runtime credentials.");
        return gatewayService.deleteRuntimeConfig(provider);
    }

    @PostMapping("/wechat/qr-login")
    public ResponseEntity<Map<String, Object>> startWechatQrLogin() {
        AuthenticatedUser admin = requireAdmin("Admin privileges required to manage channel runtime credentials.");
        Map<String, Object> body = gatewayService.startWechatQrLogin(admin.userId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PostMapping("/wechat/qr-login/{sessionId}/poll")
    public ResponseEntity<Map<String, Object>> pollWechatQrLogin(
            @PathVariable("sessionId") String sessionId, @RequestBody(required = false) WechatQrPollRequest body) {
        AuthenticatedUser admin = requireAdmin("Admin privileges required to manage channel runtime credentials.");
        String verifyCode = body == null ? null : body.verify_code();
        Map<String, Object> resp = gatewayService.pollWechatQrLogin(admin.userId(), sessionId, verifyCode);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(resp);
    }

    @DeleteMapping("/wechat/qr-login/{sessionId}")
    public ResponseEntity<Void> cancelWechatQrLogin(@PathVariable("sessionId") String sessionId) {
        AuthenticatedUser admin = requireAdmin("Admin privileges required to manage channel runtime credentials.");
        gatewayService.cancelWechatQrLogin(admin.userId(), sessionId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/digests/dispatch")
    public Map<String, Object> dispatchDigests(@RequestBody(required = false) DigestDispatchRequest body) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (body != null && body.digest_id() != null && !body.digest_id().isBlank()) {
            return gatewayService.dispatchSingleDigest(body.digest_id().trim(), user.userId(), user.isAdmin());
        }
        if (!user.isAdmin()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Admin privileges required to dispatch all pending digests.");
        }
        int limit = body == null || body.limit() == null ? 50 : body.limit();
        return gatewayService.dispatchPendingDigests(limit);
    }

    private static AuthenticatedUser requireAdmin(String message) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (!user.isAdmin()) {
            throw new WakerException(ErrorCode.FORBIDDEN, message);
        }
        return user;
    }

    public record ConnectRequest(String group_name) {}

    public record RuntimeConfigRequest(Map<String, String> values) {}

    public record WechatQrPollRequest(String verify_code) {}

    public record DigestDispatchRequest(String digest_id, Integer limit) {}
}
