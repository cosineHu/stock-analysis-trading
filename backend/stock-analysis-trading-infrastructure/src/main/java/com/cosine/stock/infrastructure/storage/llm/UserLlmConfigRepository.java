package com.cosine.stock.infrastructure.storage.llm;

import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface UserLlmConfigRepository extends CrudRepository<UserLlmConfigEntity, Long> {

    List<UserLlmConfigEntity> findByUserIdOrderByIdAsc(Long userId);

    List<UserLlmConfigEntity> findByUserIdAndEnabledTrueAndPurpose(Long userId, String purpose);

    Optional<UserLlmConfigEntity> findByUserIdAndId(Long userId, Long id);

    Optional<UserLlmConfigEntity> findByUserIdAndName(Long userId, String name);
}
