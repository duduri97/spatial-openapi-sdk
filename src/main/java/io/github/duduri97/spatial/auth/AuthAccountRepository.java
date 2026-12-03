package io.github.duduri97.spatial.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;

public interface AuthAccountRepository extends JpaRepository<AuthAccount, Long> {

    Optional<AuthAccount> findByLoginId(String loginId);

    Optional<AuthAccount> findBySsoSubject(String ssoSubject);

    Optional<AuthAccount> findByEmailBlindIndex(String emailBlindIndex);

    @Modifying
    @Query("""
            UPDATE AuthAccount a
            SET a.failedAttempts = 0, a.updatedAt = :now
            WHERE a.id = :id AND a.status = 'ACTIVE' AND a.lockedAt IS NULL
            """)
    int atomicResetFailureIfActive(@Param("id") Long id, @Param("now") Instant now);
}
