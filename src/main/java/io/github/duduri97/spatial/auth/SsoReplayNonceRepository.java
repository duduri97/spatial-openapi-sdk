package io.github.duduri97.spatial.auth;

import org.springframework.data.jpa.repository.JpaRepository;

public interface SsoReplayNonceRepository extends JpaRepository<SsoReplayNonce, String> {
}
