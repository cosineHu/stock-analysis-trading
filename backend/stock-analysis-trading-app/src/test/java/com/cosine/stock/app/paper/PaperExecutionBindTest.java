package com.cosine.stock.app.paper;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.config.DataProperties;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 绑定面锚（票02；上游 test_paper_execution_extension 绑定前置族对偶）：
 * 前置全闸 / stale revision / 费率一致性 / legacy 接管 / 启停 / 回滚。
 */
class PaperExecutionBindTest {

    @TempDir
    Path dir;

    private record Rig(PaperExecutionStore store, PaperExecutionSnapshotExe snapshots,
                       PaperExecutionServiceExe service, PaperAccountStore accounts,
                       PaperAutoRuleExe autoRules, PaperOrderExe orders, PaperLedger ledger,
                       String strategyId) { }

    private Rig rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        PaperAccountStore accounts = new PaperAccountStore(props);
        PaperExecutionStore store = new PaperExecutionStore(props);
        PaperExecutionSnapshotExe snapshots =
                new PaperExecutionSnapshotExe(StrategyRegistryHolder.registry(),
                new CompositeStrategyStore(props));
        PaperLedger ledger = new PaperLedger(accounts, null);
        PaperOrderExe orders = new PaperOrderExe(accounts, ledger, null);
        PaperAutoRuleExe autoRules = new PaperAutoRuleExe(accounts, orders, ledger);
        PaperExecutionServiceExe service =
                new PaperExecutionServiceExe(store, snapshots, accounts, autoRules);
        String strategyId = StrategyRegistryHolder.registry().all().get(0).id();
        return new Rig(store, snapshots, service, accounts, autoRules, orders, ledger, strategyId);
    }

    /** 单例注册表（测试内共享）。 */
    static final class StrategyRegistryHolder {
        static final StrategyRegistry REGISTRY =
                StrategyRegistry.withBuiltinDefaults();

        static StrategyRegistry registry() {
            return REGISTRY;
        }
    }

    private Map<String, Object> source(String strategyId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("strategy_id", strategyId);
        return source;
    }

    @Test
    void previewIsReadOnlyAndBindRequiresFreshRevision() {
        Rig rig = rig();
        rig.accounts().createAccount(7, "exec1", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        var preview = rig.service().preview(7, "exec1", source(rig.strategyId()));
        assertThat(String.valueOf(preview.get("revision"))).hasSize(64);
        assertThat(rig.store().listAll(7)).isEmpty();   // preview 不落盘
        // stale revision → 409
        assertThatThrownBy(() -> rig.service().bind(7, "exec1", source(rig.strategyId()),
                "0".repeat(64), false))
                .isInstanceOf(BizException.class).hasMessageContaining("请重新预览");
        // 正常绑定
        var binding = rig.service().bind(7, "exec1", source(rig.strategyId()),
                String.valueOf(preview.get("revision")), false);
        assertThat(binding.get("status")).isEqualTo("waiting");
        assertThat(binding.get("enabled")).isEqualTo(true);
        assertThat(listSize(binding.get("differences"))).isEqualTo(5);
    }

    private static int listSize(Object value) {
        return value instanceof List<?> l ? l.size() : -1;
    }

    @Test
    void bindPreconditionsAllGated() {
        Rig rig = rig();
        String id = rig.strategyId();
        // 账户缺失：bind 先 preview（stale revision 先拦——上游同序），正确 revision 才到账户闸
        assertThatThrownBy(() -> rig.service().bind(7, "ghost", source(id),
                "0".repeat(64), false)).hasMessageContaining("请重新预览");
        var previewGhost = rig.service().preview(7, "ghost", source(id));
        assertThatThrownBy(() -> rig.service().bind(7, "ghost", source(id),
                String.valueOf(previewGhost.get("revision")), false)).hasMessageContaining("请先创建");
        rig.accounts().createAccount(7, "exec1", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        // 本金不一致：config 形态带本金 1e6 vs 账户 5e5（current-strategy 形态会继承账户本金，不构成不一致）
        rig.accounts().createAccount(7, "half", null, 500_000.0, 0.00025, 0.001, 5.0, false);
        Map<String, Object> configSource = new LinkedHashMap<>();
        configSource.put("config", Map.of("strategy_id", id, "initial_capital", 1_000_000.0));
        var previewHalf = rig.service().preview(7, "half", configSource);
        assertThatThrownBy(() -> rig.service().bind(7, "half", configSource,
                String.valueOf(previewHalf.get("revision")), false))
                .hasMessageContaining("初始资金与回测配置不一致");
        // 本金一致但费率漂移（有成交后）
        var preview = rig.service().preview(7, "exec1", source(id));
        var binding = rig.service().bind(7, "exec1", source(id),
                String.valueOf(preview.get("revision")), false);
        assertThat(binding.get("status")).isEqualTo("waiting");
        // legacy 启用规则未接管 → 409；disable_legacy → 通过
        rig.accounts().createAccount(7, "exec2", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        rig.autoRules().createRule(7, "exec2", Map.of(
                "name", "旧规则", "match_kind", "strategy", "match_id", "s1", "size_value", 100.0));
        var preview2 = rig.service().preview(7, "exec2", source(id));
        assertThatThrownBy(() -> rig.service().bind(7, "exec2", source(id),
                String.valueOf(preview2.get("revision")), false))
                .hasMessageContaining("旧跟单规则");
        rig.service().bind(7, "exec2", source(id), String.valueOf(preview2.get("revision")), true);
        // 重绑后启用 legacy 规则 → checkAccount 拦（禁用不检查 legacy，直接成功）
        rig.service().setEnabled(7, "exec2", false);
        rig.autoRules().setEnabled(7, "exec2", rig.autoRules().listRules(7, "exec2", false)
                .get(0).get("id").toString(), true);
        assertThatThrownBy(() -> rig.service().setEnabled(7, "exec2", true))
                .hasMessageContaining("旧跟单规则");
    }

    @Test
    void foreignOrdersAndFeeDriftBlockEnable() {
        Rig rig = rig();
        String id = rig.strategyId();
        rig.accounts().createAccount(7, "exec1", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        var preview = rig.service().preview(7, "exec1", source(id));
        rig.service().bind(7, "exec1", source(id), String.valueOf(preview.get("revision")), true);
        // 外来来源订单 → 启用被拦
        rig.accounts().saveOrder(7, "exec1", Map.of(
                "id", "order_manual", "created_at", "t", "status", "pending",
                "symbol", "600519.SH", "side", "buy", "qty", 100, "source", "manual"));
        assertThatThrownBy(() -> rig.service().setEnabled(7, "exec1", true))
                .hasMessageContaining("其他来源委托");
        rig.accounts().deleteOrder(7, "exec1", "order_manual");
        // 费率漂移 → 启用被拦
        var acc = rig.accounts().findAccount(7, "exec1").orElseThrow();
        acc.put("slippage_bps", 50.0);
        rig.accounts().saveAccount(7, "exec1", acc);
        assertThatThrownBy(() -> rig.service().setEnabled(7, "exec1", true))
                .hasMessageContaining("费用已改变");
    }

    @Test
    void disableThenEnableRoundTrip() {
        Rig rig = rig();
        String id = rig.strategyId();
        rig.accounts().createAccount(7, "exec1", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        var preview = rig.service().preview(7, "exec1", source(id));
        rig.service().bind(7, "exec1", source(id), String.valueOf(preview.get("revision")), true);
        var paused = rig.service().setEnabled(7, "exec1", false);
        assertThat(paused.get("status")).isEqualTo("paused");
        var resumed = rig.service().setEnabled(7, "exec1", true);
        assertThat(resumed.get("status")).isEqualTo("waiting");
        // get 注入 differences
        assertThat(listSize(rig.service().get(7, "exec1").get("differences"))).isEqualTo(5);
        // 未绑定 get → 409
        assertThatThrownBy(() -> rig.service().get(7, "exec_none"))
                .hasMessageContaining("尚未绑定");
    }
}
