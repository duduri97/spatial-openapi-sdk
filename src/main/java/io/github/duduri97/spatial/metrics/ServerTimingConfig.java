package io.github.duduri97.spatial.metrics;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import javax.sql.DataSource;
import java.io.IOException;

/**
 * Adds a Server-Timing header that says how long a request waited for a DB connection.
 * Off unless spatial.server-timing.enabled=true: the numbers are for measuring, not for the public.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(ServerTimingConfig.ENABLED)
class ServerTimingConfig {

    static final String ENABLED = "spatial.server-timing.enabled";
    private static final String HEADER = "Server-Timing";

    @Bean
    static BeanPostProcessor timedDataSource() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                return bean instanceof DataSource source ? new TimedDataSource(source) : bean;
            }
        };
    }

    @Bean
    RequestTimingFilter requestTimingFilter() {
        return new RequestTimingFilter();
    }

    @Order(Ordered.HIGHEST_PRECEDENCE)
    static class RequestTimingFilter extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            RequestTiming.begin();
            try {
                chain.doFilter(request, response);
            } finally {
                RequestTiming.end();
            }
        }
    }

    /** Runs just before the body is written, the last moment a header can still be added. */
    @ControllerAdvice
    @ConditionalOnProperty(ENABLED)
    static class TimingHeader implements ResponseBodyAdvice<Object> {

        @Override
        public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
            return true;
        }

        @Override
        public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
                Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request, ServerHttpResponse response) {
            RequestTiming timing = RequestTiming.current();
            if (timing != null) {
                response.getHeaders().set(HEADER, timing.headerValue());
            }
            return body;
        }
    }
}
