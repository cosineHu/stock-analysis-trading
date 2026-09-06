package com.cosine.stock.infrastructure.storage.user;

import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends CrudRepository<UserEntity, Long> {

    Optional<UserEntity> findByUsername(String username);

    long countBy();

    /** 管道调度面（无请求上下文）借用第一个可用 ADMIN 身份执行（票15）。 */
    List<UserEntity> findByRoleAndStatusOrderByIdAsc(String role, String status);
}
