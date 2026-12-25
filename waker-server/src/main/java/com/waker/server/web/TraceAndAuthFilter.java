package com.waker.server.web;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.trace.TraceContext;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthController;
import com.waker.server.auth.AuthProperties;
import com.waker.server.auth.AuthService;
import com.waker.server.auth.AuthenticatedUser;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Populates {@link TraceContext} MDC and enforces JWT/PAT authentication on protected {@code /api/**} and
 * {@code /agui/**} routes while passing through {@link DispatcherType#ASYNC} SSE dispatches.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class TraceAndAuthFilter extends OncePerRequestFilter {

    public static final String TRACE_HEADER = "X-Trace-Id";
    public static final String AUTHENTICATED_USER_ATTR = "waker.authenticatedUser";

    private static final Set<String> PUBLIC_API_PATHS = Set.of(
            "/api/health",
            "/api/auth/setup-status",
            "/api/auth/providers",
            "/api/auth/initialize",
            "/api/auth/login/local",
            "/api/auth/register",
            "/api/v1/auth/setup-status",
            "/api/v1/auth/providers",
            "/api/v1/auth/initialize",
            "/api/v1/auth/login/local",
            "/api/v1/auth/register");

    private final AuthService authService;
    private final AuthProperties authProperties;

    public TraceAndAuthFilter(AuthService authService, AuthProperties authProperties) {
        this.authService = Objects.requireNonNull(authService, "authService must not be null");
        this.authProperties = Objects.requireNonNull(authProperties, "authProperties must not be null");
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return true;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (DispatcherType.ASYNC.equals(request.getDispatcherType())) {
            filterChain.doFilter(request, response);
            return;
        }

        String incomingTraceId = request.getHeader(TRACE_HEADER);
        String traceId = (incomingTraceId == null || incomingTraceId.isBlank())
                ? TraceContext.generateTraceId()
                : incomingTraceId.trim();
        response.setHeader(TRACE_HEADER, traceId);

        TraceContext baseTrace = new TraceContext(traceId, null, null, null);
        try (TraceContext.Scope ignored = baseTrace.openScope()) {
            String path = extractNormalizedPath(request);
            boolean optionalWebhookAuth = isWebhookIngressPath(path, request.getMethod());
            if (requiresAuth(path, request.getMethod()) || optionalWebhookAuth) {
                if (!authProperties.isEnabled()) {
                    AuthenticatedUser localUser =
                            new AuthenticatedUser("local-dev", "local-dev", "admin", "disabled", List.of("*"));
                    request.setAttribute(AUTHENTICATED_USER_ATTR, localUser);
                    AuthContext.set(localUser);
                    try (TraceContext.Scope ignoredUser =
                            baseTrace.withUserId(localUser.userId()).openScope()) {
                        filterChain.doFilter(request, response);
                    }
                    return;
                }

                String token = extractToken(request);
                if (token == null) {
                    if (optionalWebhookAuth) {
                        filterChain.doFilter(request, response);
                        return;
                    }
                    writeError(
                            response,
                            ErrorCode.UNAUTHORIZED,
                            ErrorCode.UNAUTHORIZED.code(),
                            "Authentication required",
                            traceId);
                    return;
                }
                try {
                    AuthenticatedUser user = authService.authenticate(token);
                    if (requiresAdminForPath(path) && !user.isAdmin()) {
                        writeError(
                                response,
                                ErrorCode.FORBIDDEN,
                                ErrorCode.FORBIDDEN.code(),
                                "Admin privileges required",
                                traceId);
                        return;
                    }
                    request.setAttribute(AUTHENTICATED_USER_ATTR, user);
                    AuthContext.set(user);
                    try (TraceContext.Scope ignoredUser =
                            baseTrace.withUserId(user.userId()).openScope()) {
                        filterChain.doFilter(request, response);
                    }
                    return;
                } catch (WakerException ex) {
                    writeError(response, ex.errorCode(), ex.code(), ex.getMessage(), traceId);
                    return;
                }
            }
            filterChain.doFilter(request, response);
        } finally {
            AuthContext.clear();
        }
    }

    private boolean requiresAuth(String path, String method) {
        if ("OPTIONS".equalsIgnoreCase(method)) {
            return false;
        }
        if (path == null) {
            return false;
        }
        if ("/agui".equals(path) || path.startsWith("/agui/")) {
            return true;
        }
        if ("/actuator".equals(path) || path.startsWith("/actuator/")) {
            return !isPublicActuatorPath(path);
        }
        if (!path.startsWith("/api/") && !"/api".equals(path)) {
            return false;
        }
        if (PUBLIC_API_PATHS.contains(path) || path.startsWith("/api/health/")) {
            return false;
        }
        if (("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
                && (path.startsWith("/api/shares/")
                        || "/api/features".equals(path)
                        || "/api/suggestions/config".equals(path)
                        || "/api/models".equals(path))) {
            return false;
        }
        return true;
    }

    private static boolean isPublicActuatorPath(String path) {
        return "/actuator/health".equals(path) || path.startsWith("/actuator/health/") || "/actuator/info".equals(path);
    }

    private static boolean requiresAdminForPath(String path) {
        return path != null
                && ("/actuator".equals(path) || path.startsWith("/actuator/"))
                && !isPublicActuatorPath(path);
    }

    private static boolean isWebhookIngressPath(String path, String method) {
        return "POST".equalsIgnoreCase(method) && path != null && path.startsWith("/api/signals/webhook/");
    }

    private static String extractNormalizedPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return null;
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    private String extractToken(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String bearer = authHeader.substring(7).trim();
            if (!bearer.isEmpty()) {
                return bearer;
            }
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if ((AuthController.ACCESS_COOKIE_NAME.equals(cookie.getName())
                                || AuthController.FRONTEND_ACCESS_COOKIE_NAME.equals(cookie.getName()))
                        && cookie.getValue() != null
                        && !cookie.getValue().isBlank()) {
                    return cookie.getValue().trim();
                }
            }
        }
        return null;
    }

    private void writeError(
            HttpServletResponse response, ErrorCode code, String errorCodeStr, String message, String traceId)
            throws IOException {
        response.setStatus(code.httpStatus());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", errorCodeStr);
        body.put("message", message);
        body.put("retryable", code.retryable());
        body.put("trace_id", traceId);
        response.getWriter().write(JsonUtils.toJson(body));
    }
}
