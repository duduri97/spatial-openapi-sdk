package io.github.duduri97.spatial.gateway;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Clean-room Gateway Boundary & Internal Caller Guard:
 * 1. Blocks external access to any `/internal/**` endpoint with 403 unless marked as internal-mesh.
 * 2. Validates single-valued `X-Caller-Service` header against an explicit caller allowlist
 *    (rejects duplicate/spoofed headers).
 */
@Component
@Order(1)
public class GatewayTrustHeaderFilter extends OncePerRequestFilter {

    public static final String CALLER_HEADER = "X-Caller-Service";
    public static final String INTERNAL_MESH_HEADER = "X-Internal-Mesh";
    private static final Set<String> ALLOWED_INTERNAL_CALLERS = Set.of("PORTAL", "MAP_WORKSPACE", "QA_CONSOLE", "ADMIN_CORE");

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (uri != null && uri.contains("/internal/")) {
            List<String> callers = Collections.list(request.getHeaders(CALLER_HEADER));
            String mesh = request.getHeader(INTERNAL_MESH_HEADER);
            if (!"true".equals(mesh) || callers.size() != 1 || !ALLOWED_INTERNAL_CALLERS.contains(callers.get(0))) {
                response.setStatus(HttpStatus.FORBIDDEN.value());
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"error\":\"INTERNAL_ROUTE_FORBIDDEN\",\"message\":\"Direct external access or invalid X-Caller-Service rejected\"}");
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    public static String requireSingleAllowedCaller(List<String> headerValues, Set<String> allowed) {
        if (headerValues == null || headerValues.size() != 1 || !allowed.contains(headerValues.get(0))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "INVALID_INTERNAL_CALLER: single allowlisted X-Caller-Service required");
        }
        return headerValues.get(0);
    }
}
