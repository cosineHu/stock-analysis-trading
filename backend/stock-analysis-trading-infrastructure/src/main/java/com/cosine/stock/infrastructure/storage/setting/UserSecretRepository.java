package com.cosine.stock.infrastructure.storage.setting;

import org.springframework.data.repository.CrudRepository;

import java.util.Optional;

public interface UserSecretRepository extends CrudRepository<UserSecretEntity, Long> {

    Optional<UserSecretEntity> findByUserIdAndProvider(Long userId, String provider);
}
