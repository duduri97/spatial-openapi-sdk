package io.github.duduri97.spatial.common;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.Duration;

/**
 * Threads for streamed downloads. The defaults do not fit a slow client: Tomcat ends an async answer after 30 seconds,
 * in the middle of a file that already said 200, and a ninth download would wait in a queue without an answer.
 * Here a download may take long, and when all threads are busy the next one gets 503 at once (GlobalExceptionHandler).
 */
@Configuration
public class DownloadConfig implements WebMvcConfigurer, DisposableBean {

    private final ThreadPoolTaskExecutor downloads = new ThreadPoolTaskExecutor();
    private final Duration longest;

    public DownloadConfig(
            @Value("${spatial.download.max-concurrent:8}") int maxConcurrent,
            @Value("${spatial.download.timeout:30m}") Duration longest) {
        this.longest = longest;
        downloads.setThreadNamePrefix("download-");
        downloads.setCorePoolSize(maxConcurrent);
        downloads.setMaxPoolSize(maxConcurrent);
        downloads.setQueueCapacity(0);
        downloads.setAllowCoreThreadTimeOut(true);
        downloads.initialize();
    }

    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        configurer.setTaskExecutor(downloads).setDefaultTimeout(longest.toMillis());
    }

    @Override
    public void destroy() {
        downloads.shutdown();
    }

    ThreadPoolTaskExecutor executor() {
        return downloads;
    }
}
