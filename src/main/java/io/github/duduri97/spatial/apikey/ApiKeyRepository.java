package io.github.duduri97.spatial.apikey;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ApiKeyRepository extends JpaRepository<ApiKey, Long> {
    List<ApiKey> findByKeyPrefix(String keyPrefix);
    Optional<ApiKey> findByKeyHash(String keyHash);
}
