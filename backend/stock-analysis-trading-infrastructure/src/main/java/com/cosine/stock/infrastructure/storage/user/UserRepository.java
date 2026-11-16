package com.cosine.stock.infrastructure.storage.user;

import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends CrudRepository<UserEntity, Long> {

    Optional<UserEntity> findByUsername(String username);

    /** 引导语义（configured）只数真实用户——SYSTEM 哨兵（id=0，V39 物化）不计。 */
    long countByIdGreaterThan(Long id);

    /** 管道调度面（无请求上下文）借用第一个可用 ADMIN 身份执行（票15）。 */
    List<UserEntity> findByRoleAndStatusOrderByIdAsc(String role, String status);

    /**
     * 调度面借用首「真实」ACTIVE ADMIN——V39 SYSTEM 哨兵（id=0，role=ADMIN）
     * 刻意排除：借用语义要的是真实用户的配置链（温度权重/密钥链），借到哨兵
     * 等于永远走默认层（MarketIndicatorsFlowTest 权重覆盖两败实证）。
     * 成员判定（requireAdmin 族）仍用 {@link #findByRoleAndStatusOrderByIdAsc}，
     * 哨兵是 ADMIN 属 V39 设计语义，两者不可混用。
     */
    default Optional<UserEntity> firstRealActiveAdmin() {
        return findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE").stream()
                .filter(u -> u.getId() != null && u.getId() > 0)
                .findFirst();
    }
}
