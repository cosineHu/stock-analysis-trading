package com.cosine.stock.infrastructure.storage.auth;

import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

/**
 * auth_tokens 读写（V31，M10a 票01）：insert（登录落库）/ hash 查询（refresh 比对）/
 * status 更新与 last_seen 触碰（经实体变更 + save）/ 用户设备清单（devices 端点）。
 */
public interface AuthTokenStore extends CrudRepository<AuthTokenEntity, Long> {

    /** 设备行定位（登录 upsert / Bearer 逐请求 ACTIVE 核对）。 */
    Optional<AuthTokenEntity> findByUserIdAndDeviceId(Long userId, String deviceId);

    /** 用户设备清单（GET /api/auth/token/devices）。 */
    List<AuthTokenEntity> findByUserId(Long userId);

    /** refresh 原文 hash 比对入口（sha256 hex → 行）。 */
    Optional<AuthTokenEntity> findByRefreshTokenHash(String refreshTokenHash);
}
