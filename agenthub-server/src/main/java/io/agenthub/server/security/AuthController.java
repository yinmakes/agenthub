package io.agenthub.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class AuthController {
    private final AuthService auth;
    private final AuditService audit;

    AuthController(AuthService auth, AuditService audit) {
        this.auth = auth;
        this.audit = audit;
    }

    @GetMapping("/auth/me")
    AuthStatus me(HttpServletRequest request) {
        if (!auth.enabled()) {
            return new AuthStatus(false, true, null);
        }
        String token = AuthFilter.readCookie(request, AuthService.COOKIE_NAME);
        var user = auth.resolveSession(token).orElse(null);
        return new AuthStatus(true, user != null, user);
    }

    @PostMapping("/auth/login")
    AuthStatus login(@RequestBody LoginRequest request, HttpServletRequest httpRequest, HttpServletResponse response) {
        var result = auth.login(request.username(), request.password(), httpRequest.getRemoteAddr());
        var cookie = ResponseCookie.from(AuthService.COOKIE_NAME, result.token())
                .httpOnly(true)
                .sameSite("Lax")
                .secure(httpRequest.isSecure())
                .path("/")
                .maxAge(auth.sessionMaxAgeSeconds())
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return new AuthStatus(auth.enabled(), true, result.user());
    }

    @PostMapping("/auth/logout")
    Map<String, Boolean> logout(HttpServletRequest request, HttpServletResponse response) {
        String token = AuthFilter.readCookie(request, AuthService.COOKIE_NAME);
        var actor = auth.resolveSession(token).orElse(null);
        auth.logout(token, actor);
        var expired = ResponseCookie.from(AuthService.COOKIE_NAME, "")
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, expired.toString());
        return Map.of("ok", true);
    }

    @PostMapping("/auth/password")
    Map<String, Boolean> changePassword(@RequestBody ChangePasswordRequest request, HttpServletRequest httpRequest) {
        if (!auth.enabled()) {
            throw new IllegalArgumentException("当前未开启登录鉴权");
        }
        var user = actor(httpRequest);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        String token = AuthFilter.readCookie(httpRequest, AuthService.COOKIE_NAME);
        auth.changePassword(user, request.currentPassword(), request.newPassword(), token);
        return Map.of("ok", true);
    }

    @GetMapping("/users")
    List<AuthService.UserInfo> users() {
        return auth.listUsers();
    }

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    AuthService.UserInfo createUser(@RequestBody CreateUserRequest request, HttpServletRequest httpRequest) {
        return auth.createUser(request.username(), request.displayName(), request.password(), request.role(),
                actor(httpRequest));
    }

    @PutMapping("/users/{id}")
    AuthService.UserInfo updateUser(@PathVariable String id, @RequestBody UpdateUserRequest request,
                                    HttpServletRequest httpRequest) {
        return auth.updateUser(id, request.displayName(), request.role(), request.enabled(), request.password(),
                actor(httpRequest));
    }

    @GetMapping("/audit-logs")
    List<AuditService.AuditEntry> auditLogs(@RequestParam(defaultValue = "50") int limit) {
        return audit.recent(limit);
    }

    private static AuthService.UserInfo actor(HttpServletRequest request) {
        return (AuthService.UserInfo) request.getAttribute(AuthFilter.USER_ATTR);
    }

    record LoginRequest(String username, String password) {}
    record ChangePasswordRequest(String currentPassword, String newPassword) {}
    record AuthStatus(boolean enabled, boolean authenticated, AuthService.UserInfo user) {}
    record CreateUserRequest(String username, String displayName, String password, String role) {}
    record UpdateUserRequest(String displayName, String role, Boolean enabled, String password) {}
}
