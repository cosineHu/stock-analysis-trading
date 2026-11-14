package com.cosine.stock.app.data.executor;

import com.cosine.stock.client.dto.EffectiveRouteVO;
import com.cosine.stock.client.dto.UserRoutingCmd;
import com.cosine.stock.client.dto.UserRoutingVO;
import com.cosine.stock.client.exception.DataSourceErrors;
import com.cosine.stock.domain.data.DataProvider;
import com.cosine.stock.domain.data.DataSet;
import com.cosine.stock.domain.data.UserRoutingPreference;
import com.cosine.stock.infrastructure.storage.datasource.UserDatasetRoutingStore;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 用户数据集路由偏好读写（票18）：dataset → provider 偏好仅影响该用户触发的
 * 按需取数；与票11 全局能力路由矩阵并存 —— 未设置的 dataset 经
 * {@link UserRoutingPreference} 落回全局矩阵主源，全局矩阵只读、永不被本用例修改（AC3）。
 */
@Component
public class UserRoutingCmdExe {

    private final UserDatasetRoutingStore store;

    public UserRoutingCmdExe(UserDatasetRoutingStore store) {
        this.store = store;
    }

    /** 设置（或覆盖）单数据集路由偏好。 */
    public UserRoutingVO set(long userId, UserRoutingCmd cmd) {
        DataSet dataSet = parseDataSet(cmd.dataset());
        DataProvider provider = parseProvider(cmd.provider());
        int priority = cmd.priority() == null ? 0 : cmd.priority();
        store.upsert(new UserDatasetRoutingStore.UserRoute(
                userId, dataSet.name(), provider.name(), priority, null));
        return toVO(store.find(userId, dataSet.name()).orElseThrow());
    }

    /** 移除偏好（该 dataset 落回全局矩阵）。 */
    public void remove(long userId, String dataset) {
        store.delete(userId, parseDataSet(dataset).name());
    }

    public List<UserRoutingVO> list(long userId) {
        return store.listByUser(userId).stream().map(UserRoutingCmdExe::toVO).toList();
    }

    /** 生效路由（用户偏好叠加全局矩阵；source 标明每条的来源）。 */
    public List<EffectiveRouteVO> effective(long userId) {
        Map<DataSet, DataProvider> userRoutes = new EnumMap<>(DataSet.class);
        store.listByUser(userId).forEach(r ->
                userRoutes.put(DataSet.valueOf(r.dataset()), DataProvider.valueOf(r.provider())));
        return UserRoutingPreference.effectiveAll(userRoutes).values().stream()
                .map(r -> new EffectiveRouteVO(r.dataSet().name(), r.provider().name(),
                        r.source().name()))
                .toList();
    }

    private static UserRoutingVO toVO(UserDatasetRoutingStore.UserRoute route) {
        return new UserRoutingVO(route.dataset(), route.provider(), route.priority(),
                route.updatedAt());
    }

    /** fail-closed：未知 dataset → DS-002。 */
    private static DataSet parseDataSet(String raw) {
        if (raw == null || raw.isBlank()) {
            throw DataSourceErrors.schemaInvalid("dataset", "dataset 必填");
        }
        try {
            return DataSet.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw DataSourceErrors.schemaInvalid("dataset", "未知数据集: " + raw);
        }
    }

    /** fail-closed：未知 provider → DS-002。 */
    private static DataProvider parseProvider(String raw) {
        if (raw == null || raw.isBlank()) {
            throw DataSourceErrors.schemaInvalid("provider", "provider 必填");
        }
        try {
            return DataProvider.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw DataSourceErrors.schemaInvalid("provider", "未知数据源: " + raw);
        }
    }
}
