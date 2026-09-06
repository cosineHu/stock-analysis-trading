package com.cosine.stock.infrastructure.storage.notify;

import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface NotificationChannelRepository extends CrudRepository<NotificationChannelEntity, Long> {

    List<NotificationChannelEntity> findByUserIdOrderByIdAsc(Long userId);

    Optional<NotificationChannelEntity> findByUserIdAndId(Long userId, Long id);

    Optional<NotificationChannelEntity> findByUserIdAndName(Long userId, String name);
}
