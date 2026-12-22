package io.agenthub.server.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 统一的资源归属、可见性与智能体使用授权判定规则。
 * 当 {@code agenthub.auth.enabled=false} 时返回 {@link Actor#local()}，保持本机免登录体验。
 */
public final class AccessControl {
    public static final String PRIVATE = "PRIVATE";
    public static final String SHARED = "SHARED";
    public static final String RESTRICTED = "RESTRICTED";
    private static final Set<String> ALLOWED_ROLES = Set.of("ADMIN", "BUILDER", "VIEWER");

    private AccessControl() {}

    public static Actor actor(HttpServletRequest request) {
        return Actor.from(request);
    }

    public static String defaultStoredOwner(String ownerId) {
        return ownerId == null ? "" : ownerId.strip();
    }

    public static String defaultStoredVisibility(String visibility) {
        return visibility == null || visibility.isBlank() ? SHARED : visibility.strip().toUpperCase(Locale.ROOT);
    }

    public static String normalizeResourceVisibility(String raw, boolean authEnabled) {
        if (raw == null || raw.isBlank()) {
            return authEnabled ? PRIVATE : SHARED;
        }
        String value = raw.strip().toUpperCase(Locale.ROOT);
        if (!PRIVATE.equals(value) && !SHARED.equals(value)) {
            throw new IllegalArgumentException("可见性须为 PRIVATE 或 SHARED");
        }
        return value;
    }

    public static String normalizeAgentVisibility(String raw, boolean authEnabled) {
        if (raw == null || raw.isBlank()) {
            return authEnabled ? PRIVATE : SHARED;
        }
        String value = raw.strip().toUpperCase(Locale.ROOT);
        if (!PRIVATE.equals(value) && !SHARED.equals(value) && !RESTRICTED.equals(value)) {
            throw new IllegalArgumentException("可见性须为 PRIVATE、SHARED 或 RESTRICTED");
        }
        return value;
    }

    public static List<String> normalizeAllowedRoles(List<String> roles) {
        if (roles == null || roles.isEmpty()) return List.of();
        var unique = new LinkedHashSet<String>();
        for (String role : roles) {
            if (role == null || role.isBlank()) continue;
            String normalized = role.strip().toUpperCase(Locale.ROOT);
            if (!ALLOWED_ROLES.contains(normalized)) {
                throw new IllegalArgumentException("授权角色须为 ADMIN、BUILDER 或 VIEWER");
            }
            unique.add(normalized);
        }
        return List.copyOf(new ArrayList<>(unique));
    }

    public static List<String> normalizeAllowedUsers(List<String> userIds) {
        if (userIds == null || userIds.isEmpty()) return List.of();
        var unique = new LinkedHashSet<String>();
        for (String id : userIds) {
            if (id == null || id.isBlank()) continue;
            unique.add(id.strip());
        }
        return List.copyOf(new ArrayList<>(unique));
    }

    public static boolean sameOwner(String a, String b) {
        return defaultStoredOwner(a).equals(defaultStoredOwner(b));
    }

    public static boolean canReadResource(Actor actor, String ownerId, String visibility) {
        if (!actor.authEnabled() || actor.isAdmin() || actor.owns(ownerId)) {
            return true;
        }
        return SHARED.equals(defaultStoredVisibility(visibility));
    }

    public static boolean canManageResource(Actor actor, String ownerId) {
        if (!actor.authEnabled() || actor.isAdmin()) {
            return true;
        }
        return actor.isBuilder() && actor.owns(ownerId);
    }

    public static boolean canUseAgent(Actor actor, String ownerId, String visibility,
                                      List<String> allowedUserIds, List<String> allowedRoles) {
        if (!actor.authEnabled() || actor.isAdmin() || actor.owns(ownerId)) {
            return true;
        }
        String vis = defaultStoredVisibility(visibility);
        if (SHARED.equals(vis)) {
            return true;
        }
        if (RESTRICTED.equals(vis)) {
            if (allowedUserIds != null && !actor.userId().isEmpty() && allowedUserIds.contains(actor.userId())) {
                return true;
            }
            return allowedRoles != null && !actor.role().isEmpty() && allowedRoles.contains(actor.role());
        }
        return false;
    }

    public static void requireReadable(Actor actor, String ownerId, String visibility, String message) {
        if (!canReadResource(actor, ownerId, visibility)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, message);
        }
    }

    public static void requireManageable(Actor actor, String ownerId, String message) {
        if (!canManageResource(actor, ownerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, message);
        }
    }

    public static void requireUsable(Actor actor, String ownerId, String visibility,
                                     List<String> allowedUserIds, List<String> allowedRoles, String message) {
        if (!canUseAgent(actor, ownerId, visibility, allowedUserIds, allowedRoles)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, message);
        }
    }

    public record Actor(String userId, String username, String role, boolean authEnabled) {
        private static final Actor LOCAL = new Actor("", "", "ADMIN", false);

        public Actor {
            userId = userId == null ? "" : userId;
            username = username == null ? "" : username;
            role = role == null ? "" : role.strip().toUpperCase(Locale.ROOT);
        }

        public static Actor local() {
            return LOCAL;
        }

        public static Actor from(HttpServletRequest request) {
            if (request == null) return LOCAL;
            Object attr = request.getAttribute(AuthFilter.USER_ATTR);
            if (!(attr instanceof AuthService.UserInfo user)) return LOCAL;
            return new Actor(user.id(), user.username(), user.role(), true);
        }

        public boolean isAdmin() {
            return !authEnabled || "ADMIN".equals(role);
        }

        public boolean isBuilder() {
            return authEnabled && "BUILDER".equals(role);
        }

        public boolean isViewer() {
            return authEnabled && "VIEWER".equals(role);
        }

        public boolean owns(String ownerId) {
            return ownerId != null && !ownerId.isBlank() && ownerId.equals(userId);
        }
    }
}
