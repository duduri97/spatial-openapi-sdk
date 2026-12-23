package io.github.duduri97.spatial.metrics;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;

public interface ApiUsageRollupRepository extends JpaRepository<ApiUsageRollup, Long> {

    /** Adds inside the database, so servers saving at the same time do not overwrite each other. Returns 0 if there is no row yet. */
    @Modifying
    @Query("""
            UPDATE ApiUsageRollup r
            SET r.requestCount = r.requestCount + :requests, r.errorCount = r.errorCount + :errors,
                r.totalLatencyMs = r.totalLatencyMs + :latencyMs
            WHERE r.apiKey = :apiKey AND r.endpoint = :endpoint AND r.usageDate = :usageDate
            """)
    int add(@Param("apiKey") String apiKey, @Param("endpoint") String endpoint, @Param("usageDate") LocalDate usageDate,
            @Param("requests") long requests, @Param("errors") long errors, @Param("latencyMs") long latencyMs);

    @Query("SELECT COALESCE(SUM(r.requestCount), 0) FROM ApiUsageRollup r WHERE r.apiKey = :apiKey AND r.usageDate = :usageDate")
    long sumDailyRequests(@Param("apiKey") String apiKey, @Param("usageDate") LocalDate usageDate);
}
