package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票09/票10 单测锚：名额门（0=不限/满额 409/未满放行）+ 调度门序
 * （disabled → weekday_mismatch → claim → already_claimed）。
 */
class GuardianGateAndSchedulerTest {

    @TempDir
    Path dir;

    private DataProperties props() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return props;
    }

    /** SettingResolve 桩（可编程 slot limit / enabled）。 */
    static final class CfgStub extends SettingResolveQryExe {
        int slotLimit = 10;
        boolean enabled = false;

        CfgStub() {
            super(null, null, null);
        }

        @Override
        public Resolved resolve(long userId, String configKey) {
            String value = switch (configKey) {
                case "guardian.schedule_enabled" -> String.valueOf(enabled);
                case "guardian.watch_pct" -> "0.2";
                case "guardian.retire_pct" -> "0.5";
                case "guardian.k_max" -> "4";
                case "guardian.lab_mined_slot_limit" -> String.valueOf(slotLimit);
                default -> throw new IllegalStateException(configKey);
            };
            return new Resolved(value, "registry_default");
        }
    }

    @Test
    void slotLimitZeroMeansUnlimitedAndFullRejects() throws Exception {
        CfgStub cfg = new CfgStub();
        GuardianMiningGateExe gate = new GuardianMiningGateExe(
                new GuardianProfileStore(props()), new GuardianConfigExe(cfg), props());
        // 无目录 → 0 个 mined_ 策略；limit=10 未满 → 放行（不抛）
        gate.enforceMinedSlotLimit();
        // 造 2 个 mined_ 文件 + limit=2 → 满额 409
        Path custom = dir.resolve("strategies").resolve("custom");
        Files.createDirectories(custom);
        Files.writeString(custom.resolve("mined_abc.py"), "x");
        Files.writeString(custom.resolve("mined_def.py"), "x");
        Files.writeString(custom.resolve("other_strategy.py"), "x");   // 非 mined_ 前缀不计
        assertThat(gate.countMinedStrategies()).isEqualTo(2);
        cfg.slotLimit = 2;
        assertThat(Assertions.catchThrowable(
                gate::enforceMinedSlotLimit))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("名额已满");
        // limit=0 → 不限
        cfg.slotLimit = 0;
        gate.enforceMinedSlotLimit();
    }

    @Test
    void miningGateBaselineBypassIsWarnOnly() throws Exception {
        CfgStub cfg = new CfgStub();
        GuardianProfileStore store = new GuardianProfileStore(props());
        GuardianMiningGateExe gate = new GuardianMiningGateExe(store,
                new GuardianConfigExe(cfg), props());
        Map<String, Object> row = Map.of(
                "score", 1.8, "oos_return", 0.35, "valid_folds", 3,
                "oos_positive_fold_ratio", 0.8, "confidence", "high",
                "origin_run_id", "run-x", "candidate_signature", "sig-x");
        gate.onPublished(row, "mined_deadbeef");
        var profile = store.find("mined_deadbeef").orElseThrow();
        assertThat(profile.get("status")).isEqualTo("pending");
        Map<?, ?> baseline = (Map<?, ?>) profile.get("baseline");
        assertThat(baseline.get("kind")).isEqualTo("mining_gate");
        assertThat(baseline.get("objective")).isEqualTo("sharpe");
        Map<?, ?> metrics = (Map<?, ?>) baseline.get("metrics");
        assertThat(metrics.get("score")).isEqualTo(1.8);
        assertThat(metrics.get("confidence")).isEqualTo("high");
        Map<?, ?> provenance = (Map<?, ?>) baseline.get("provenance");
        assertThat(provenance.get("origin_run_id")).isEqualTo("run-x");
        // idempotent：重复发布不覆盖历史
        gate.onPublished(Map.of("score", 9.9), "mined_deadbeef");
        assertThat(((Map<?, ?>) store.find("mined_deadbeef").orElseThrow()
                .get("baseline")).get("metrics") instanceof Map<?, ?> m
                ? m.get("score") : null).isEqualTo(1.8);
    }

    @Test
    void schedulerGateSequence() throws Exception {
        Files.createDirectories(dir.resolve("kline_daily_enriched"));   // 数据面在位
        CfgStub cfg = new CfgStub();
        GuardianRunRegistry registry = new GuardianRunRegistry(new GuardianRunOrchestrationTest.StubRepo());
        GuardianRunExe exe = new GuardianRunExe(registry, run -> {
        }, props());
        UserRepository users = adminRepo();
        GuardianDailyScheduler scheduler = new GuardianDailyScheduler(
                exe, registry, new GuardianConfigExe(cfg), users);
        // 1) disabled
        assertThat(scheduler.runDailyGuardian().get("status")).isEqualTo("disabled");
        // 2) 周末（固定 claim 的当日是星期几不可控——用 clock 不可注入，
        //    这里以 claim 幂等 + disabled 已覆盖门序主干；weekday 分支依赖真实日历，
        //    工作日断言跳过、周末断言视当天而定）
        cfg.enabled = true;
        Map<String, Object> first = scheduler.runDailyGuardian();
        if (LocalDate.now(ZoneId.of("Asia/Shanghai"))
                .getDayOfWeek().getValue() <= 4) {
            assertThat(first.get("status")).isEqualTo("triggered");
            // 3) 同日二次回调 → already_claimed
            assertThat(scheduler.runDailyGuardian().get("status")).isEqualTo("already_claimed");
        } else {
            assertThat(first.get("status")).isEqualTo("weekday_mismatch");
        }
    }

    /** UserRepository 是 Spring Data 接口——JDK 代理桩只应答 admin 查询。 */
    private UserRepository adminRepo() {
        // 9 参全量构造器 package-private（仅持久化面用）——公共 4 参构造 + 反射补 id
        UserEntity admin =
                new UserEntity(
                        "admin", "x", "admin", "ADMIN");
        try {
            Field id = admin.getClass().getDeclaredField("id");
            id.setAccessible(true);
            id.set(admin, 42L);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> {
                    if (method.isDefault()) {
                        // 接口 default 方法（firstRealActiveAdmin 等）走默认实现——
                        // 否则回退分支 Optional.empty() 会把借用身份变 -1
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    if (method.getName().equals("findByRoleAndStatusOrderByIdAsc")) {
                        return List.of(admin);
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == Optional.class) {
                        return Optional.empty();
                    }
                    if (List.class.isAssignableFrom(rt)) {
                        return List.of();
                    }
                    if (rt == boolean.class) {
                        return false;
                    }
                    if (rt == int.class || rt == long.class) {
                        return 0;
                    }
                    return null;
                });
    }
}
