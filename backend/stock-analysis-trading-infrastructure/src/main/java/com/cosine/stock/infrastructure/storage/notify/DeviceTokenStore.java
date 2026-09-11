package com.cosine.stock.infrastructure.storage.notify;

import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

/**
 * device_tokens 读写（V31，M10a 票02）：按 user+platform+channel 定位行做 upsert
 * （ON CONFLICT 语义经「定位 → 覆盖写」实现，与 PushSubscriptionRepository 同口径）。
 */
public interface DeviceTokenStore extends CrudRepository<DeviceTokenEntity, Long> {

    Optional<DeviceTokenEntity> findByUserIdAndPlatformAndChannel(Long userId, String platform,
                                                                  String channel);

    List<DeviceTokenEntity> findByUserId(Long userId);
}
