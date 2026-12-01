package io.github.duduri97.spatial.apikey;

import io.github.duduri97.spatial.metrics.ApiUsageMetricsService;
import io.github.duduri97.spatial.monitor.ActivityMonitorService;
import io.github.duduri97.spatial.monitor.RequestCorrelationFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private final ApiKeyService apiKeyService;
    private final ApiUsageMetricsService metricsService;
    private final ActivityMonitorService monitorService;
    private final TokenBucketRateLimiter rateLimiter;

    public ApiKeyAuthFilter(
            ApiKeyService apiKeyService,
            ApiUsageMetricsService metricsService,
            ActivityMonitorService monitorService,
            TokenBucketRateLimiter rateLimiter) {
        this.apiKeyService = apiKeyService;
        this.metricsService = metricsService;
        this.monitorService = monitorService;
        this.rateLimiter = rateLimiter;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/openapi/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String keyValue = request.getHeader("X-API-Key");
        if (keyValue == null || keyValue.isBlank()) {
            keyValue = request.getParameter("apiKey");
        }

        String reqId = (String) request.getAttribute(RequestCorrelationFilter.ATTR_NAME);
        String layerParam = request.getParameter("layer");

        if (keyValue == null || keyValue.isBlank()) {
            monitorService.recordApiAccess(reqId, "missing-key", request.getMethod(), request.getRequestURI(), null, 401, 1L, "API_KEY_MISSING");
            writeJsonError(response, 401, "API_KEY_MISSING", "Provide X-API-Key header or apiKey query parameter.");
            return;
        }

        ApiKey apiKey = apiKeyService.findByKeyValue(keyValue);
        if (apiKey == null) {
            monitorService.recordApiAccess(reqId, "invalid-key", request.getMethod(), request.getRequestURI(), null, 401, 1L, "API_KEY_INVALID");
            writeJsonError(response, 401, "API_KEY_INVALID", "Unknown API key.");
            return;
        }

        String maskedActor = maskKeyIdentifier(keyValue);

        if (apiKey.getStatus() != ApiKey.Status.APPROVED) {
            monitorService.recordApiAccess(reqId, maskedActor, request.getMethod(), request.getRequestURI(), null, 403, 1L, "API_KEY_NOT_APPROVED");
            writeJsonError(response, 403, "API_KEY_NOT_APPROVED", "API key status is " + apiKey.getStatus());
            return;
        }

        if (!rateLimiter.tryAcquire(keyValue)) {
            response.setHeader("Retry-After", "1");
            monitorService.recordApiAccess(reqId, maskedActor, request.getMethod(), request.getRequestURI(), layerParam, 429, 1L, "RATE_LIMIT_EXCEEDED");
            writeJsonError(response, 429, "RATE_LIMIT_EXCEEDED", "Per-second token bucket rate limit exceeded.");
            return;
        }

        long usedToday = metricsService.getTodayRequestCount(keyValue);
        if (usedToday >= apiKey.getDailyQuota()) {
            monitorService.recordApiAccess(reqId, maskedActor, request.getMethod(), request.getRequestURI(), layerParam, 429, 1L, "DAILY_QUOTA_EXCEEDED");
            writeJsonError(response, 429, "DAILY_QUOTA_EXCEEDED", "Daily quota limit reached: " + apiKey.getDailyQuota());
            return;
        }

        long start = System.nanoTime();
        boolean isError = false;
        try {
            filterChain.doFilter(request, response);
            isError = response.getStatus() >= 400;
        } catch (Exception ex) {
            isError = true;
            throw ex;
        } finally {
            long latencyMs = Math.max(1L, (System.nanoTime() - start) / 1_000_000L);
            metricsService.record(keyValue, request.getRequestURI(), latencyMs, isError);
            monitorService.recordApiAccess(
                    reqId,
                    maskedActor,
                    request.getMethod(),
                    request.getRequestURI(),
                    layerParam,
                    response.getStatus(),
                    latencyMs,
                    isError ? "HTTP_" + response.getStatus() : null
            );
        }
    }

    private String maskKeyIdentifier(String keyValue) {
        if (keyValue == null || keyValue.length() <= 6) {
            return "key-***";
        }
        return keyValue.substring(0, 6) + "***";
    }

    private void writeJsonError(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}
