package com.waker.server.tools;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.mcp.McpClientManager;
import com.waker.runtime.mcp.McpServerConfig;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes MCP server listing, global/personal configurations, and health checks for the authenticated user.
 */
@RestController
@RequestMapping("/api/mcp")
public final class McpController {

    private final McpClientManager mcpClientManager;

    public McpController(McpClientManager mcpClientManager) {
        this.mcpClientManager = Objects.requireNonNull(mcpClientManager, "mcpClientManager must not be null");
    }

    @GetMapping("/servers")
    public Map<String, Object> listServers() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        List<Map<String, Object>> servers = listAccessible(user).stream()
                .map(McpController::toSanitizedServerView)
                .toList();
        return Map.of("servers", servers, "total", servers.size());
    }

    @GetMapping("/config")
    public Map<String, Object> getGlobalConfig() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return toFrontendMcpConfig(listAccessible(user).stream()
                .filter(s -> s.scope() == McpServerConfig.Scope.GLOBAL)
                .toList());
    }

    @GetMapping("/personal/config")
    public Map<String, Object> getPersonalConfig() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return toFrontendMcpConfig(mcpClientManager.listServers().stream()
                .filter(s -> s.scope() == McpServerConfig.Scope.PERSONAL)
                .filter(s -> Objects.equals(user.userId(), s.ownerUserId()))
                .toList());
    }

    @PostMapping("/servers/{name}/health")
    public Map<String, Object> checkHealth(@PathVariable("name") String name) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        McpServerConfig server = mcpClientManager
                .getServer(name)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "MCP server not found: " + name));
        if (!canAccess(server, user)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "MCP server not found: " + name);
        }
        McpClientManager.McpHealthReport report = mcpClientManager.checkHealth(name, user.userId());
        Map<String, Object> body = new LinkedHashMap<>();
        String statusStr =
                report.status() == null ? "DISCONNECTED" : report.status().name();
        boolean healthy = report.status() == McpClientManager.HealthStatus.HEALTHY;
        String checkedAtStr =
                report.checkedAt() == null ? "" : report.checkedAt().toString();
        body.put("server_name", report.serverName());
        body.put("owner_key", report.ownerKey());
        body.put("status", statusStr);
        body.put("healthy", healthy);
        body.put("reconnect_attempts", report.reconnectAttempts());
        body.put("tool_count", report.toolCount());
        body.put("checked_at", checkedAtStr);
        body.put("message", report.detail());
        body.put("detail", report.detail());
        // Preserve legacy camelCase aliases for backward compatibility
        body.put("serverName", report.serverName());
        body.put("ownerKey", report.ownerKey());
        body.put("reconnectAttempts", report.reconnectAttempts());
        body.put("toolCount", report.toolCount());
        body.put("checkedAt", checkedAtStr);
        return body;
    }

    private List<McpServerConfig> listAccessible(AuthenticatedUser user) {
        return mcpClientManager.listServers().stream()
                .filter(s -> canAccess(s, user))
                .toList();
    }

    private static boolean canAccess(McpServerConfig server, AuthenticatedUser user) {
        if (server.scope() == McpServerConfig.Scope.GLOBAL || user.isAdmin()) {
            return true;
        }
        return Objects.equals(user.userId(), server.ownerUserId());
    }

    private static Map<String, Object> toSanitizedServerView(McpServerConfig s) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", s.name());
        item.put("scope", s.scope().name().toLowerCase(Locale.ROOT));
        item.put("transport", s.transport().name().toLowerCase(Locale.ROOT));
        item.put("enabled", s.enabled());
        if (s.url() != null) {
            item.put("url", s.url());
        }
        item.put("prefix_tool_names", s.prefixToolNames());
        item.put("allow_tools", s.allowTools());
        item.put("deny_tools", s.denyTools());
        item.put("oauth_enabled", s.oauth() != null && s.oauth().enabled());
        return item;
    }

    private static Map<String, Object> toFrontendMcpConfig(List<McpServerConfig> servers) {
        Map<String, Object> mcpServers = new LinkedHashMap<>();
        for (McpServerConfig s : servers) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("enabled", s.enabled());
            item.put("type", s.transport().name().toLowerCase(Locale.ROOT));
            if (s.url() != null) {
                item.put("url", s.url());
            }
            item.put("description", s.name() + " MCP server");
            mcpServers.put(s.name(), item);
        }
        return Map.of("mcp_servers", mcpServers);
    }
}
