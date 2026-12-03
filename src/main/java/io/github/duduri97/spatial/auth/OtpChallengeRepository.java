package io.github.duduri97.spatial.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface OtpChallengeRepository extends JpaRepository<OtpChallenge, Long> {

    Optional<OtpChallenge> findTopByEmailBlindIndexAndPurposeOrderByCreatedAtDesc(String emailBlindIndex, String purpose);

    long countByEmailBlindIndexAndCreatedAtAfter(String emailBlindIndex, Instant after);

    List<OtpChallenge> findByEmailBlindIndexAndPurposeAndStatus(String emailBlindIndex, String purpose, String status);

    @Modifying
    @Query("""
            UPDATE OtpChallenge c
            SET c.status = 'USED', c.usedAt = :now
            WHERE c.id = :id
              AND c.status = 'SENT'
              AND c.usedAt IS NULL
              AND c.expiresAt > :now
            """)
    int atomicConsume(@Param("id") Long id, @Param("now") Instant now);
}
