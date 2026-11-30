package com.trading.scanner.config;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Protects the admin API (/admin/**): when {@code admin.api.token} (env ADMIN_API_TOKEN) is set, every request
 * must carry it in the {@code X-Admin-Token} header, otherwise it is rejected with 401. With no token configured
 * the API behaves as before (open to whoever can reach the port) and a warning is logged at startup, so the
 * server address must then be limited to 127.0.0.1 or the Tailscale address (SERVER_ADDRESS).
 */
@Slf4j
@Component
public class AdminTokenFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Admin-Token";

    @Value("${admin.api.token:}")
    private String token = "";

    @PostConstruct
    void warnWhenOpen() {
        if (token == null || token.isBlank()) {
            log.warn("[ADMIN_API] No admin.api.token configured: /admin/** is not token-protected. "
                    + "Set ADMIN_API_TOKEN and keep SERVER_ADDRESS at 127.0.0.1 or the Tailscale address.");
        } else {
            log.info("[ADMIN_API] /admin/** requires the {} header", HEADER);
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return token == null || token.isBlank() || path == null || !path.startsWith("/admin/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String supplied = request.getHeader(HEADER);
        if (supplied != null && MessageDigest.isEqual(
                supplied.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response);
            return;
        }
        log.warn("[ADMIN_API] rejected {} {} from {}: missing or wrong {}",
                request.getMethod(), request.getRequestURI(), request.getRemoteAddr(), HEADER);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"admin token required\"}");
    }
}
