package io.agenthub.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(1)
public class LocalConsoleFilter extends OncePerRequestFilter {
    private final boolean authEnabled;
    private final Set<String> allowedOrigins;

    public LocalConsoleFilter(@Value("${agenthub.auth.enabled:false}") boolean authEnabled,
                              @Value("${agenthub.auth.allowed-origins:}") String origins) {
        this.authEnabled = authEnabled;
        this.allowedOrigins = origins == null || origins.isBlank()
                ? Set.of()
                : Arrays.stream(origins.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                .map(String::toLowerCase).collect(Collectors.toSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String host = request.getHeader("Host");
        String origin = request.getHeader("Origin");
        if (!authEnabled) {
            boolean localHost = host != null && host.matches("(?i)(localhost|127\\.0\\.0\\.1)(:[0-9]{1,5})?");
            if (!localHost || (origin != null && !origin.equalsIgnoreCase("http://" + host))) {
                response.sendError(403);
                return;
            }
        } else if (origin != null) {
            boolean sameOrigin = host != null && (origin.equalsIgnoreCase("http://" + host)
                    || origin.equalsIgnoreCase("https://" + host));
            if (!sameOrigin && !allowedOrigins.contains(origin.toLowerCase())) {
                response.sendError(403);
                return;
            }
        }
        response.setHeader("X-Content-Type-Options", "nosniff");
        chain.doFilter(request, response);
    }
}
