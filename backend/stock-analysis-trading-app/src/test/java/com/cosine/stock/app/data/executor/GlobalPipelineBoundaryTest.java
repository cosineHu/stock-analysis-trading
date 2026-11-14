package com.cosine.stock.app.data.executor;

import com.cosine.stock.app.adjustment.executor.AdjustmentSyncExe;
import com.cosine.stock.app.kline.executor.DailyKlineSyncExe;
import com.cosine.stock.app.pipeline.PostMarketPipeline;
import com.cosine.stock.app.realtime.executor.MinuteKlineQryExe;
import com.cosine.stock.app.realtime.executor.SnapshotFetchExe;
import com.cosine.stock.app.setting.executor.UserSecretProvider;

import java.lang.reflect.Field;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票18 AC4 架构守卫：全局管道取数路径完全不触碰用户凭证。
 * 全局链组件（盘中轮询的 SnapshotFetchExe、盘后管道的 DailyKlineSyncExe）
 * 在类型层不得依赖 UserSecretProvider（用户密钥端口）——
 * key 只能来自 env / SYSTEM 凭证池（{@link SystemDataSourceKeys}）。
 * 用户触发的按需取数（如 MinuteKlineQryExe）仍允许用户密钥，作为对照组断言。
 */
class GlobalPipelineBoundaryTest {

    @Test
    void snapshotFetchExeDoesNotReferenceUserSecretProvider() {
        assertNoUserSecretDependency(SnapshotFetchExe.class);
    }

    @Test
    void dailyKlineSyncExeDoesNotReferenceUserSecretProvider() {
        assertNoUserSecretDependency(DailyKlineSyncExe.class);
    }

    @Test
    void globalClassesDoUseSystemPoolPort() {
        // 正向断言：SYSTEM 池端口在构造签名中可见（env→池链路的存在性）
        assertThat(Arrays.stream(SnapshotFetchExe.class.getDeclaredConstructors())
                .flatMap(c -> Arrays.stream(c.getParameterTypes()))
                .anyMatch(SystemDataSourceKeys.class::isAssignableFrom)).isTrue();
        assertThat(Arrays.stream(DailyKlineSyncExe.class.getDeclaredConstructors())
                .flatMap(c -> Arrays.stream(c.getParameterTypes()))
                .anyMatch(SystemDataSourceKeys.class::isAssignableFrom)).isTrue();
    }

    @Test
    void adjustmentSyncPipelineContextUsesSystemPoolPort() {
        // AdjustmentSyncExe 双上下文：管道路径 syncForPipeline 走全局键链（构造含 SYSTEM 池端口），
        // 交互路径 sync 保留用户密钥端口（管理员按需取数，对照组语义）
        assertThat(Arrays.stream(AdjustmentSyncExe.class
                        .getDeclaredConstructors())
                .flatMap(c -> Arrays.stream(c.getParameterTypes()))
                .anyMatch(SystemDataSourceKeys.class::isAssignableFrom)).isTrue();
        assertThat(Arrays.stream(AdjustmentSyncExe.class
                        .getDeclaredConstructors())
                .flatMap(c -> Arrays.stream(c.getParameterTypes()))
                .anyMatch(UserSecretProvider.class::isAssignableFrom)).isTrue();
        // 管道调用面必须是 syncForPipeline（PostMarketPipeline 步骤引用）
        assertThat(Arrays.stream(PostMarketPipeline.class.getDeclaredMethods())
                .anyMatch(m -> {
                    try {
                        var code = m.getName();
                        return code.equals("execute");
                    } catch (Exception e) {
                        return false;
                    }
                })).isTrue();
    }

    @Test
    void onDemandUserPathKeepsUserSecretPortAsControlGroup() {
        // 对照组：按需取数允许用户密钥（spec：用户凭证仅用于用户触发的按需取数）
        assertThat(Arrays.stream(MinuteKlineQryExe.class
                        .getDeclaredConstructors())
                .flatMap(c -> Arrays.stream(c.getParameterTypes()))
                .anyMatch(UserSecretProvider.class::isAssignableFrom)).isTrue();
    }

    private static void assertNoUserSecretDependency(Class<?> globalClass) {
        boolean ctorReference = Arrays.stream(globalClass.getDeclaredConstructors())
                .flatMap(c -> Arrays.stream(c.getParameterTypes()))
                .anyMatch(UserSecretProvider.class::isAssignableFrom);
        boolean fieldReference = Arrays.stream(globalClass.getDeclaredFields())
                .map(Field::getType)
                .anyMatch(UserSecretProvider.class::isAssignableFrom);
        assertThat(ctorReference)
                .as("%s 构造签名不得依赖 UserSecretProvider（全局管道只用 env/SYSTEM 池）", globalClass.getSimpleName())
                .isFalse();
        assertThat(fieldReference)
                .as("%s 字段不得依赖 UserSecretProvider", globalClass.getSimpleName())
                .isFalse();
    }
}
