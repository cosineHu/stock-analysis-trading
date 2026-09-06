package com.cosine.stock.infrastructure.storage.datasource;

import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface UserDataSourceRepository extends CrudRepository<UserDataSourceEntity, Long> {

    List<UserDataSourceEntity> findByUserIdOrderByIdAsc(Long userId);

    Optional<UserDataSourceEntity> findByUserIdAndId(Long userId, Long id);

    Optional<UserDataSourceEntity> findByUserIdAndName(Long userId, String name);
}
