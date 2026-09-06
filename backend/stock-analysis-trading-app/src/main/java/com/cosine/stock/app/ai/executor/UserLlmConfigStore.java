package com.cosine.stock.app.ai.executor;

import com.cosine.stock.domain.setting.LlmPurpose;
import com.cosine.stock.infrastructure.storage.llm.UserLlmConfigEntity;
import com.cosine.stock.infrastructure.storage.llm.UserLlmConfigRepository;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * {@link LlmConfigStore} 的 Spring Data 实现：只透出启用的配置；
 * 同组多条时默认标记优先、其后新者优先（id 大者优先），保证解析链确定性。
 */
@Component
public class UserLlmConfigStore implements LlmConfigStore {

    private final UserLlmConfigRepository repository;

    public UserLlmConfigStore(UserLlmConfigRepository repository) {
        this.repository = repository;
    }

    @Override
    public Optional<Snapshot> findById(long userId, long configId) {
        return repository.findByUserIdAndId(userId, configId).map(UserLlmConfigStore::toSnapshot);
    }

    @Override
    public Optional<Snapshot> findEnabledByPurpose(long userId, LlmPurpose purpose) {
        return preferred(repository.findByUserIdAndEnabledTrueAndPurpose(userId, purpose.name()));
    }

    @Override
    public Optional<Snapshot> findEnabledDefault(long userId) {
        return preferred(repository.findByUserIdAndEnabledTrueAndPurpose(userId, LlmPurpose.DEFAULT.name()));
    }

    @Override
    public List<Snapshot> listByUser(long userId) {
        return repository.findByUserIdOrderByIdAsc(userId).stream()
                .map(UserLlmConfigStore::toSnapshot)
                .toList();
    }

    private static Optional<Snapshot> preferred(List<UserLlmConfigEntity> candidates) {
        return candidates.stream()
                .max(Comparator.<UserLlmConfigEntity>comparingInt(e -> e.isDefault() ? 1 : 0)
                        .thenComparingLong(UserLlmConfigEntity::getId))
                .map(UserLlmConfigStore::toSnapshot);
    }

    static Snapshot toSnapshot(UserLlmConfigEntity e) {
        return new Snapshot(e.getId(), e.getName(), e.getProviderType(), e.getBaseUrl(),
                e.getModelName(), LlmPurpose.valueOf(e.getPurpose()), e.isDefault());
    }
}
