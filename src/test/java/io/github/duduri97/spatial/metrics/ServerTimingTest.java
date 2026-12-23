package io.github.duduri97.spatial.metrics;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** One connection in the pool, so a request has to wait whenever somebody else holds it. */
@SpringBootTest(properties = {
        "spatial.server-timing.enabled=true",
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.url=jdbc:h2:mem:timingdb;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spatial.ratelimit.store=memory"
})
@AutoConfigureMockMvc
class ServerTimingTest {

    private static final String TILE = "/tiles/v1/14/13970/6344.mvt";
    private static final long HELD_MS = 300;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DataSource dataSource;

    @Test
    void sayHowLongTheRequestWaitedForAConnection() throws Exception {
        assertThat(timing("db-wait")).isLessThan(HELD_MS / 2.0);

        CompletableFuture<Double> waited;
        try (Connection held = dataSource.getConnection()) {
            assertThat(held.isValid(1)).isTrue();
            waited = CompletableFuture.supplyAsync(() -> timing("db-wait"));
            Thread.sleep(HELD_MS);
        }
        assertThat(waited.get()).isGreaterThan(HELD_MS / 2.0);
    }

    @Test
    void countTheTimeAConnectionIsHeldWithinTheWholeRequest() throws Exception {
        String header = header();
        double held = value(header, "db-hold");
        assertThat(held).isPositive();
        assertThat(value(header, "app")).isGreaterThanOrEqualTo(held + value(header, "db-wait") - 0.02);
    }

    private double timing(String name) {
        try {
            return value(header(), name);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String header() throws Exception {
        String header = mockMvc.perform(get(TILE)).andReturn().getResponse().getHeader("Server-Timing");
        assertThat(header).isNotNull();
        return header;
    }

    private static double value(String header, String name) {
        Matcher found = Pattern.compile(name + ";dur=([0-9.]+)").matcher(header);
        assertThat(found.find()).isTrue();
        return Double.parseDouble(found.group(1));
    }
}
