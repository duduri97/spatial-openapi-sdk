package io.github.duduri97.spatial.gis;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

@Configuration
class PointDensityConfig {

    /** The source is a setting so that the benchmark can compare them: "live" counts at every request. */
    @Bean
    PointDensity pointDensity(DataSource dataSource, Environment environment,
                              @Value("${spatial.density.source:auto}") String source,
                              @Value("${spatial.density.query-timeout-seconds:5}") int timeoutSeconds) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // Not on H2: there the limit would stay on the pooled connection, and stop someone else's long export.
        if (environment.acceptsProfiles(Profiles.of("postgres"))) {
            jdbc.setQueryTimeout(timeoutSeconds);
        }
        boolean kept = environment.acceptsProfiles(Profiles.of("postgis")) && !"live".equals(source);
        return new PointDensity(jdbc, kept ? PostgisTileRepository.OVERVIEW_MAX_ZOOM : -1);
    }
}
