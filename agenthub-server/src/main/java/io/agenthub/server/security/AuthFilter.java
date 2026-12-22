package io.agenthub.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 认证、RBAC 与关键操作审计过滤器。
 * {@code agenthub.auth.enabled=false} 时直接放行以保持本机单人开发体验。
 */
@Component
@Order(2)
public class AuthFilter extends OncePerRequestFilter {
    public static final String USER_ATTR = "agenthub.currentUser";
    public static final String API_KEY_ATTR = "agenthub.currentApiKey";

    private final AuthService auth;
    private final AuditService audit;
    private final ApiKeyService apiKeys;
    private final boolean demoEnabled;

    AuthFilter(AuthService auth, AuditService audit, ApiKeyService apiKeys,
               @Value("${agenthub.demo.enabled:true}") boolean demoEnabled) {
        this.auth = auth;
        this.audit = audit;
        this.apiKeys = apiKeys;
        this.demoEnabled = demoEnabled;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        // 开放 API（/api/v1/**）无论控制台是否开启登录，均强制要求有效 API Key。
        if (path.startsWith("/api/v1/")) {
            String rawKey = extractApiKey(request);
            var principalOpt = apiKeys.authenticate(rawKey, auth.enabled());
            if (principalOpt.isEmpty()) {
                writeOpenApiUnauthorized(response);
                return;
            }
            ApiKeyService.ApiKeyPrincipal principal = principalOpt.get();
            request.setAttribute(API_KEY_ATTR, principal.key());
            if (principal.owner() != null) {
                request.setAttribute(USER_ATTR, principal.owner());
            }
            chain.doFilter(request, response);
            return;
        }
        if (!auth.enabled()) {
            chain.doFilter(request, response);
            return;
        }
        if (!path.startsWith("/api/") || isPublic(request.getMethod(), path)) {
            chain.doFilter(request, response);
            return;
        }
        String token = readCookie(request, AuthService.COOKIE_NAME);
        var userOpt = auth.resolveSession(token);
        if (userOpt.isEmpty()) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "请先登录");
            return;
        }
        AuthService.UserInfo user = userOpt.get();
        request.setAttribute(USER_ATTR, user);
        String method = request.getMethod();
        if (!allowed(user.role(), method, path)) {
            audit.record(user, method + " " + path, "api", path, "DENIED", "角色 " + user.role() + " 无权操作");
            writeJsonError(response, HttpServletResponse.SC_FORBIDDEN, "当前角色无权执行此操作");
            return;
        }
        chain.doFilter(request, response);
        if (isAuditedMutation(method, path) && response.getStatus() >= 200 && response.getStatus() < 400) {
            audit.record(user, method + " " + path, resourceType(path), path, "SUCCESS",
                    "HTTP " + response.getStatus());
        }
    }

    private boolean isPublic(String method, String path) {
        if ("/api/health".equals(path)
                || "/api/auth/login".equals(path)
                || "/api/auth/logout".equals(path)
                || "/api/auth/me".equals(path)) {
            return true;
        }
        // 内置演示能力 preview_report 通过本机回环 HTTP 调用该静态夹具接口，开启登录且启用演示时需放行。
        return demoEnabled && "GET".equals(method) && "/api/demo/report".equals(path);
    }

    private static boolean allowed(String role, String method, String path) {
        if ("ADMIN".equals(role)) return true;
        if (path.startsWith("/api/users") || path.startsWith("/api/audit-logs")) return false;
        if (path.startsWith("/api/model-settings")) return "GET".equals(method);
        if ("BUILDER".equals(role)) {
            return true;
        }
        // VIEWER：只读浏览 + 发起任务运行 + 管理自己的多轮对话与 API Key
        if (path.equals("/api/api-keys") || path.startsWith("/api/api-keys/")) {
            return "GET".equals(method) || "POST".equals(method) || "PUT".equals(method) || "DELETE".equals(method);
        }
        if ("GET".equals(method)) {
            return !path.startsWith("/api/capabilities/mcp-tools");
        }
        if ("POST".equals(method)) {
            return "/api/auth/password".equals(path)
                    || "/api/runs".equals(path)
                    || (path.startsWith("/api/runs/") && path.endsWith("/cancel"))
                    || "/api/conversations".equals(path)
                    || (path.startsWith("/api/conversations/") && path.endsWith("/messages"));
        }
        if ("PATCH".equals(method) || "DELETE".equals(method)) {
            return path.startsWith("/api/conversations/");
        }
        return false;
    }

    private static boolean isAuditedMutation(String method, String path) {
        if ("GET".equals(method) || path.startsWith("/api/users") || path.startsWith("/api/auth/")) return false;
        return path.startsWith("/api/capabilities")
                || path.startsWith("/api/model-settings")
                || path.startsWith("/api/agents")
                || path.endsWith("/publish")
                || ("DELETE".equals(method) && (path.startsWith("/api/skills/") || path.startsWith("/api/releases/")))
                || (path.startsWith("/api/evals") && path.endsWith("/runs"));
    }

    private static String resourceType(String path) {
        if (path.startsWith("/api/capabilities")) return "capability";
        if (path.startsWith("/api/model-settings")) return "model";
        if (path.startsWith("/api/agents")) return "agent";
        if (path.startsWith("/api/skills")) return "skill";
        if (path.startsWith("/api/evals")) return "eval";
        return "api";
    }

    static String readCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) return cookie.getValue();
        }
        return null;
    }

    private static String extractApiKey(HttpServletRequest request) {
        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && authHeader.length() > 7
                && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authHeader.substring(7).strip();
        }
        String headerKey = request.getHeader("X-API-Key");
        return headerKey == null ? null : headerKey.strip();
    }

    private static void writeOpenApiUnauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(
                "{\"message\":\"无效或已过期的 API Key\",\"error\":{\"message\":\"无效或已过期的 API Key\",\"type\":\"authentication_error\"}}");
    }

    private static void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"message\":\"" + message + "\"}");
    }
}
