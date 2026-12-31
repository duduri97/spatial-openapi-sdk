package io.github.duduri97.spatial.metrics;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TimedDataSourceTest {

    @Test
    void waitingAndHoldingDoNotCountTheSameTimeTwice() throws Exception {
        DataSource source = mock(DataSource.class);
        when(source.getConnection()).thenReturn(mock(Connection.class));
        TimedDataSource timed = new TimedDataSource(source);
        timed.getConnection().close();

        long startedAt = System.nanoTime();
        RequestTiming.begin();
        try {
            for (int i = 0; i < 20_000; i++) {
                timed.getConnection().close();
            }
            double whole = (System.nanoTime() - startedAt) / 1e6;
            double sum = 0;
            for (String part : RequestTiming.current().headerValue().split(", ")) {
                sum += part.startsWith("db-") ? Double.parseDouble(part.substring(part.indexOf('=') + 1)) : 0;
            }
            assertThat(sum).isLessThanOrEqualTo(whole + 0.02);
        } finally {
            RequestTiming.end();
        }
    }
}
