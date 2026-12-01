package io.github.duduri97.spatial;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class SpatialOpenapiSdkApplication {

    public static void main(String[] args) {
        SpringApplication.run(SpatialOpenapiSdkApplication.class, args);
    }
}
