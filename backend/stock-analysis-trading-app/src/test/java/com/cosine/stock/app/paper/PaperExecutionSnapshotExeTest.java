package com.cosine.stock.app.paper;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParamType;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.config.DataProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 快照冻结锚（票01；上游 test_paper_execution_extension 的拒绝面 + revision
 * 稳定性对偶）：拒绝不钳制 / 负值归一 / revision 稳定 / Source 形态 /
 * 组合感知（checkpoint §三十二：组合冻结 + revision 往返 + 定义变更检出）。
 */
class PaperExecutionSnapshotExeTest {

    private final CompositeStrategyStore compositeStore = compositeStore();

    private final PaperExecutionSnapshotExe exe =
            new PaperExecutionSnapshotExe(StrategyRegistry.withBuiltinDefaults(), compositeStore);

    private static CompositeStrategyStore compositeStore() {
        try {
            DataProperties props = new DataProperties();
            props.setDir(Files.createTempDirectory("paper-snap-test")
                    .toAbsolutePath().toString());
            return new CompositeStrategyStore(props);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 任取一个内建策略 id（26 内建首个）。 */
    private String anyStrategyId() {
        return StrategyRegistry.withBuiltinDefaults().all().get(0).id();
    }

    /** Source 形态（三选一契约）：带 config 时顶层只放 config，strategy_id 入 config。 */
    private Map<String, Object> source(String strategyId, Map<String, Object> extra) {
        Map<String, Object> source = new LinkedHashMap<>();
        if (extra != null) {
            Map<String, Object> config = new LinkedHashMap<>(extra);
            config.putIfAbsent("strategy_id", strategyId);
            source.put("config", config);
        } else {
            source.put("strategy_id", strategyId);
        }
        return source;
    }

    @Test
    void freezeProducesSixteenKeySnapshotWithStableRevision() {
        var frozen = exe.freeze(source(anyStrategyId(), null), null);
        var snapshot = frozen.snapshot();
        assertThat(snapshot).containsKeys("strategy_id", "name", "params", "overrides", "symbols",
                "asset_type", "timeframe", "entry_fill", "exit_fill", "fees", "initial_capital",
                "max_positions", "max_exposure_pct", "position_sizing", "dependencies",
                "definition_revision", "source");
        assertThat(snapshot.get("asset_type")).isEqualTo("stock");
        assertThat(snapshot.get("entry_fill")).isEqualTo("open_t+1");
        assertThat(frozen.revision()).hasSize(64);
        // revision 稳定：同配置再冻结一致
        assertThat(exe.freeze(source(anyStrategyId(), null), null).revision())
                .isEqualTo(frozen.revision());
        // overrides 冻结 display_limit=0（不截断契约）
        assertThat(((Map<?, ?>) snapshot.get("overrides")).get("display_limit")).isEqualTo(0);
        // differences 5 条
        assertThat(PaperExecutionSnapshotExe.DIFFERENCES).hasSize(5);
    }

    @Test
    void unknownConfigKeyAndBadParamRejectedNotClamped() {
        // 未知配置键
        assertThatThrownBy(() -> exe.freeze(source(anyStrategyId(),
                Map.of("no_such_key", 1)), null))
                .isInstanceOf(BizException.class).hasMessageContaining("未知字段");
        // 参数越界（拒绝不钳制——domain StrategyParams.of 先拦：above/below max/min）
        String id = anyStrategyId();
        var schema = StrategyRegistry.withBuiltinDefaults().find(id).orElseThrow().paramsSchema();
        String floatParamId = schema.stream()
                .filter(p -> p.type() == StrategyParamType.FLOAT)
                .findFirst().map(StrategyParam::id).orElse(null);
        if (floatParamId != null) {
            double max = schema.stream().filter(p -> p.id().equals(floatParamId))
                    .findFirst().orElseThrow().max();
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("params", Map.of(floatParamId, max + 1000));
            assertThatThrownBy(() -> exe.freeze(source(id, config), null))
                    .hasMessageContaining(floatParamId);
        }
        // 未知参数键
        assertThatThrownBy(() -> exe.freeze(source(id,
                Map.of("params", Map.of("__nope__", 1))), null))
                .hasMessageContaining("未知策略参数");
    }

    @Test
    void unsupportedShapesRejected() {
        String id = anyStrategyId();
        assertThatThrownBy(() -> exe.freeze(source(id, Map.of("asset_type", "etf")), null))
                .hasMessageContaining("仅支持 A 股日线");
        assertThatThrownBy(() -> exe.freeze(source(id, Map.of("entry_fill", "close_t")), null))
                .hasMessageContaining("次日开盘");
        assertThatThrownBy(() -> exe.freeze(source(id, Map.of("minute_fill", true)), null))
                .hasMessageContaining("分钟成交");
        assertThatThrownBy(() -> exe.freeze(source(id, Map.of("mode", "full_sample")), null))
                .hasMessageContaining("独立全样本");
        assertThatThrownBy(() -> exe.freeze(source(id,
                Map.of("position_policy", Map.of("kind", "equal_risk"))), null))
                .hasMessageContaining("自定义仓位策略");
        assertThatThrownBy(() -> exe.freeze(source(id, Map.of("max_positions", 0)), null))
                .hasMessageContaining("字段超出范围");
        // 空 strategy
        assertThatThrownBy(() -> exe.freeze(Map.of(), null))
                .hasMessageContaining("请选择策略");
        assertThatThrownBy(() -> exe.freeze(source("__no_such__", null), null))
                .hasMessageContaining("策略不存在");
    }

    @Test
    void riskFieldNormalizationAndTakeProfitPairing() {
        String id = anyStrategyId();
        // 负 trailing_stop 归一为 abs（回测同口径）；负 stop_loss 保留字面
        var frozen = exe.freeze(source(id, Map.of(
                "trailing_stop", -0.05, "stop_loss", -0.06)), null);
        var overrides = (Map<?, ?>) frozen.snapshot().get("overrides");
        assertThat(overrides.get("trailing_stop")).isEqualTo(0.05);
        assertThat(overrides.get("stop_loss")).isEqualTo(-0.06);
        // take-profit 配对残缺 / 倒挂
        assertThatThrownBy(() -> exe.freeze(source(id, Map.of(
                "trailing_take_profit_activate", 0.2)), null))
                .hasMessageContaining("移动止盈");
        assertThatThrownBy(() -> exe.freeze(source(id, Map.of(
                "trailing_take_profit_activate", 0.1, "trailing_take_profit_drawdown", 0.5)), null))
                .hasMessageContaining("移动止盈");
        // 越界
        assertThatThrownBy(() -> exe.freeze(source(id, Map.of("take_profit", 9.9)), null))
                .hasMessageContaining("风控字段超出范围");
    }

    @Test
    void currentStrategyInheritsAccountMoneyParams() {
        Map<String, Object> account = Map.of(
                "initial_cash", 500000.0,
                "commission_pct", 0.0005,
                "stamp_tax_pct", 0.002,
                "slippage_bps", 8.0);
        var frozen = exe.freeze(source(anyStrategyId(), null), account);
        var snapshot = frozen.snapshot();
        assertThat(snapshot.get("initial_capital")).isEqualTo(500000.0);
        var fees = (Map<?, ?>) snapshot.get("fees");
        assertThat(fees.get("commission_pct")).isEqualTo(0.0005);
        assertThat(fees.get("slippage_bps")).isEqualTo(8.0);
        // 回测配置形态不继承
        var configFrozen = exe.freeze(source(anyStrategyId(), Map.of("initial_capital", 100.0)), null);
        assertThat(configFrozen.snapshot().get("initial_capital")).isEqualTo(100.0);
    }

    @Test
    void checkRevisionDetectsDefinitionChange() {
        var frozen = exe.freeze(source(anyStrategyId(), null), null);
        exe.checkRevision(frozen.snapshot());   // 通过
        var tampered = new LinkedHashMap<>(frozen.snapshot());
        tampered.put("definition_revision", "0".repeat(64));
        assertThatThrownBy(() -> exe.checkRevision(tampered))
                .hasMessageContaining("策略定义已变更");
    }

    @Test
    void compositeSnapshotFreezesWithStableRevisionAndChildrenHash() {
        // 组合感知（checkpoint §三十二）：冻结走组合 META（schema = merge_mode/
        // min_confirm），revision = 组合定义面 hash——稳定、可复检、变更可检
        var registry = StrategyRegistry.withBuiltinDefaults();
        var combo = CompositeStrategy.guardianCombo(
                registry.all().get(0).id(), registry.all().get(1).id(), "甲", "乙");
        compositeStore.save(combo);
        var frozen = exe.freeze(source(combo.id(), null), null);
        assertThat(frozen.snapshot().get("name")).isEqualTo(combo.name());
        assertThat(frozen.revision()).hasSize(64);
        assertThat(exe.freeze(source(combo.id(), null), null).revision())
                .isEqualTo(frozen.revision());
        // 组合 schema 内参数接受、schema 外仍拒（拒绝不钳制）
        exe.freeze(source(combo.id(), Map.of("params", Map.of("merge_mode", "union"))), null);
        assertThatThrownBy(() -> exe.freeze(source(combo.id(),
                Map.of("params", Map.of("no_such", 1))), null))
                .isInstanceOf(BizException.class).hasMessageContaining("未知策略参数");
        // revision 往返 + 篡改检出；组合换子（不同 id 派生）revision 必变
        exe.checkRevision(frozen.snapshot());
        Map<String, Object> tampered = new LinkedHashMap<>(frozen.snapshot());
        tampered.put("definition_revision", "0".repeat(64));
        assertThatThrownBy(() -> exe.checkRevision(tampered))
                .hasMessageContaining("策略定义已变更");
        var other = CompositeStrategy.guardianCombo(
                registry.all().get(1).id(), registry.all().get(2).id(), "丙", "丁");
        compositeStore.save(other);
        assertThat(exe.freeze(source(other.id(), null), null).revision())
                .isNotEqualTo(frozen.revision());
    }
}
