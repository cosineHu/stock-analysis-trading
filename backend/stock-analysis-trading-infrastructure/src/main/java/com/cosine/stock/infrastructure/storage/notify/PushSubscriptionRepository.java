package com.cosine.stock.infrastructure.storage.notify;

import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface PushSubscriptionRepository extends CrudRepository<PushSubscriptionEntity, Long> {

    List<PushSubscriptionEntity> findByUserId(Long userId);

    Optional<PushSubscriptionEntity> findByEndpoint(String endpoint);
}
