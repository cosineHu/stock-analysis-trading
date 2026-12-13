package com.cosine.stock.infrastructure.storage.user;

import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends CrudRepository<UserEntity, Long> {

    Optional<UserEntity> findByUsername(String username);

    /**
     * 注册共用互斥点：须在覆盖计数、角色分配、插入的同一个事务内调用。
     * V39 保证 SYSTEM 行存在；空结果必须失败，不能退化为无锁注册。
     */
    @Query("SELECT id FROM users WHERE id = 0 FOR UPDATE")
    Optional<Long> lockSystemUserForRegistration();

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

    /**
     * 成员判定：userId 是否为 ACTIVE ADMIN（{@code requireAdmin} 族单点）。
     *
     * <p>此前该判定在 {@code EventAdminCmdExe} / {@code KnowledgeExe} 各抄一份
     * （同族第 3、4 处正在出现时收拢——M107）：抄三遍的语义一旦有哪一处漏掉
     * {@code status=ACTIVE} 过滤，缺的就只在那条写面静默放开。**与
     * {@link #firstRealActiveAdmin()} 不可混用**：后者是「借用身份」，刻意
     * 排除 V39 SYSTEM 哨兵（id=0）；本方法判「是不是管理员」，哨兵属 ADMIN
     * 是 V39 设计语义（同旧 javadoc 口径）。
     */
    default boolean isAdminMember(long userId) {
        return findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE").stream()
                .map(UserEntity::getId)
                .anyMatch(id -> id != null && id == userId);
    }
}
