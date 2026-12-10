package io.github.duduri97.spatial.telemetry;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface TelemetryEventRepository extends JpaRepository<TelemetryEvent, Long> {

    List<TelemetryEvent> findByCreatedAtAfterOrderByCreatedAtAsc(Instant since);
}
