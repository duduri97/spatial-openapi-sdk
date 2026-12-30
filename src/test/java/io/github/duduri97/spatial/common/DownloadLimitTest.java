package io.github.duduri97.spatial.common;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

/** Over real HTTP: MockMvc does not show whether 200 was already sent when the download was refused. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spatial.download.max-concurrent=1")
class DownloadLimitTest {

    @LocalServerPort
    private int port;
    @Autowired
    private DownloadConfig config;

    @Test
    void refusesADownloadWhenAllThreadsAreBusy() throws Exception {
        CountDownLatch slowClientIsDone = new CountDownLatch(1);
        var slow = config.executor().submit(() -> {
            slowClientIsDone.await();
            return null;
        });
        try {
            HttpResponse<String> refused = export();
            assertThat(refused.statusCode()).isEqualTo(503);
            assertThat(refused.headers().firstValue("Retry-After")).hasValue("30");
            assertThat(refused.body()).contains("TOO_MANY_DOWNLOADS");
        } finally {
            slowClientIsDone.countDown();
        }
        slow.get();
        for (int i = 0; i < 50 && config.executor().getActiveCount() > 0; i++) {
            Thread.sleep(20);
        }
        HttpResponse<String> served = export();
        assertThat(served.statusCode()).isEqualTo(200);
        assertThat(served.body()).contains("Seoul City Hall");
    }

    private HttpResponse<String> export() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/openapi/v1/features/export"))
                    .header("X-API-Key", "demo-spatial-key-2026").build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
