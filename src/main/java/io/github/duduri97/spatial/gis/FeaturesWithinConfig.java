package io.github.duduri97.spatial.gis;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

@Configuration
class FeaturesWithinConfig {

    /** The method is a setting so that the benchmark can compare them: box, whole or pieces. */
    @Bean
    FeaturesWithin featuresWithin(DataSource dataSource, Environment environment,
                                  @Value("${spatial.analysis.within:auto}") String method,
                                  @Value("${spatial.analysis.max-rows-read:200000}") int maxRowsRead,
                                  @Value("${spatial.analysis.query-timeout-seconds:5}") int timeoutSeconds) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(timeoutSeconds);
        boolean postgis = environment.acceptsProfiles(Profiles.of("postgis"));
        return !postgis || "box".equals(method)
                ? new PlainFeaturesWithin(jdbc, maxRowsRead)
                : new PostgisFeaturesWithin(jdbc, "pieces".equals(method));
    }
}
