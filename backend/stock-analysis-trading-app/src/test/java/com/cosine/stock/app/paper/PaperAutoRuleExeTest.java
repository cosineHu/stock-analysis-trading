package com.cosine.stock.app.paper;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.infrastructure.config.DataProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 自动规则锚（票05；上游 test_paper_auto_max_positions /
 * test_paper_auto_sell_cap / test_paper_arena 对偶）：校验枚举范围 / CRUD
 * 404 语义 / side=auto 方向解析 / max_positions 只拦新标的 / 卖出封顶 /
 * arena fail-closed 零部分创建。
 */
class PaperAutoRuleExeTest {

    @TempDir
    Path dir;

    private PaperAccountStore store() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new PaperAccountStore(props);
    }

    private record Rig(PaperAccountStore store, PaperAutoRuleExe auto, PaperOrderExe orders, PaperLedger ledger) { }

    private Rig rig() {
        PaperAccountStore store = store();
        PaperOrderExeTest.StubMarket market = new PaperOrderExeTest.StubMarket();
        PaperLedger ledger = new PaperLedger(store, market);
        PaperOrderExe orders = new PaperOrderExe(store, ledger, market);
        return new Rig(store, new PaperAutoRuleExe(store, orders, ledger), orders, ledger);
    }

    private static Map<String, Object> rule(String matchKind, String matchId, String side,
                                            String sizeMode, Object sizeValue, int maxPositions) {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("name", "跟单·" + matchId);
        rule.put("match_kind", matchKind);
        rule.put("match_id", matchId);
        rule.put("side", side);
        rule.put("size_mode", sizeMode);
        rule.put("size_value", sizeValue);
        rule.put("order_type", "next_open");
        rule.put("cooldown_days", 5);
        rule.put("max_positions", maxPositions);
        rule.put("enabled", true);
        return rule;
    }

    @Test
    void validateRuleEnumeratesAllBounds() {
        Rig rig = rig();
        // 非法：空名 / 坏 match_kind / 坏 match_id / side=auto+rule / size_value<=0 / pct>100 / 坏 order_type / 负 cooldown / 非整 max_positions
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("strategy", "s1", "auto", "fixed_amount", 1000, 0), "name", " ")))
                .hasMessageContaining("规则名称不能为空");
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("strategy", "s1", "auto", "fixed_amount", 1000, 0), "name", "n", "match_kind", "other")))
                .hasMessageContaining("match_kind 非法");
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("rule", " ", "buy", "fixed_amount", 1000, 0), "name", "n")))
                .hasMessageContaining("match_id 不能为空");
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("rule", "r1", "auto", "fixed_amount", 1000, 0), "name", "n")))
                .hasMessageContaining("side=auto (跟信号方向) 仅支持匹配策略");
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("strategy", "s1", "auto", "fixed_amount", 0, 0), "name", "n")))
                .hasMessageContaining("size_value 必须是正数");
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("strategy", "s1", "auto", "pct_equity", 101, 0), "name", "n")))
                .hasMessageContaining("不能超过 100");
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("strategy", "s1", "auto", "fixed_amount", 1000, 0), "name", "n", "order_type", "limit")))
                .hasMessageContaining("order_type 非法");
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("strategy", "s1", "auto", "fixed_amount", 1000, 0), "name", "n", "cooldown_days", -1)))
                .hasMessageContaining("cooldown_days 必须是非负整数");
        assertThatThrownBy(() -> rig.auto().validateRule(
                with(rule("strategy", "s1", "auto", "fixed_amount", 1000, 0), "name", "n", "max_positions", 1.5)))
                .hasMessageContaining("max_positions 必须是非负整数");
        // 合法通过（不抛）
        rig.auto().validateRule(rule("strategy", "s1", "auto", "fixed_amount", 1000, 0));
    }

    private static Map<String, Object> with(Map<String, Object> base, String k1, Object v1, Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        if (k1 != null) {
            out.put(k1, v1);
        }
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    @Test
    void crudAndMissingRuleSemantics() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        var created = rig.auto().createRule(7, "default",
                rule("strategy", "ma_golden_cross", "auto", "fixed_amount", 50000, 0));
        assertThat(String.valueOf(created.get("id"))).startsWith("arule_");
        assertThat(created.get("side")).isEqualTo("auto");
        assertThat(created.get("cooldown_days")).isEqualTo(5);
        assertThat(rig.auto().listRules(7, "default", false)).hasSize(1);
        // enabled 开关
        assertThat(rig.auto().setEnabled(7, "default", String.valueOf(created.get("id")), false))
                .isNotNull();
        assertThat(rig.auto().listRules(7, "default", true)).isEmpty();   // enabledOnly 过滤
        // 不存在 → null（API 层转 404）
        assertThat(rig.auto().setEnabled(7, "default", "arule_missing", true)).isNull();
        assertThat(rig.auto().deleteRule(7, "default", "arule_missing")).isFalse();
        assertThat(rig.auto().deleteRule(7, "default", String.valueOf(created.get("id")))).isTrue();
    }

    @Test
    void onRuleEventsResolvesSideMaxPositionsAndSellCap() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        // max_positions=1：第一个信号建仓 → 新标的被拦
        rig.auto().createRule(7, "default", rule("strategy", "s1", "auto", "fixed_amount", 100000, 1));
        var buyEvent = event("strategy", "s1", "600519.SH", "buy_signal", 10.0);
        var created1 = rig.auto().onRuleEvents(7, "default", List.of(buyEvent));
        assertThat(created1).hasSize(1);
        assertThat(created1.get(0).get("side")).isEqualTo("buy");
        // 第二个新标的：槽位已占 → 跳过（无订单产生）
        var blocked = rig.auto().onRuleEvents(7, "default",
                List.of(event("strategy", "s1", "000001.SZ", "buy_signal", 20.0)));
        assertThat(blocked).isEmpty();
        // 无方向语义事件（auto）→ 忽略
        assertThat(rig.auto().onRuleEvents(7, "default",
                List.of(event("strategy", "s1", "600519.SH", "price_alert", 10.0)))).isEmpty();
        // 卖出信号（auto=全平）：买入规则已进冷却（cooldown 5，同日 0 天 < 5）——
        // 另建一条 cooldown=0 的规则承接卖出（上游 cooldown 门对买卖一体生效）
        rig.store().appendFill(7, "default",
                PaperOrderExeTest.seedFill(1, "2020-01-02", "600519.SH", 100, 10.0));
        rig.ledger().materialize(7, "default");
        rig.auto().createRule(7, "default",
                with(rule("strategy", "s1", "auto", "fixed_amount", 100000, 0), "cooldown_days", 0));
        var sells = rig.auto().onRuleEvents(7, "default",
                List.of(event("strategy", "s1", "600519.SH", "sell_signal", 11.0)));
        assertThat(sells).hasSize(1);
        assertThat(sells.get(0).get("side")).isEqualTo("sell");
        assertThat(sells.get(0).get("qty")).isEqualTo(100);   // auto 出场 = 全平
        assertThat(String.valueOf(sells.get(0).get("source"))).startsWith("auto:");
    }

    private static Map<String, Object> event(String source, String strategyId,
                                             String symbol, String type, double price) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("source", source);
        ev.put("strategy_id", strategyId);
        ev.put("rule_id", null);
        ev.put("type", type);
        ev.put("symbol", symbol);
        ev.put("price", price);
        return ev;
    }

    @Test
    void arenaBatchCreateFailClosed() {
        Rig rig = rig();
        // 空来源 / 超额来源
        assertThatThrownBy(() -> rig.auto().arenaBatchCreate(7, Map.of("initial_cash", 1000000.0, "sources", List.of())))
                .hasMessageContaining("至少需要一个来源");
        assertThatThrownBy(() -> rig.auto().arenaBatchCreate(7, Map.of("initial_cash", 1000000.0,
                "sources", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21))))
                .hasMessageContaining("单次最多创建 20 个对比账户");
        // 坏规则混入 → 400 且零写入（fail-closed）
        Map<String, Object> good = Map.of("match_kind", "strategy", "match_id", "s1", "size_value", 10.0);
        Map<String, Object> bad = Map.of("match_kind", "strategy", "match_id", "s2", "size_value", 0.0);
        assertThatThrownBy(() -> rig.auto().arenaBatchCreate(7,
                Map.of("initial_cash", 1000000.0, "name_prefix", "第一期-", "sources", List.of(good, bad))))
                .hasMessageContaining("size_value 必须是正数");
        assertThat(rig.store().listUserIds()).isEmpty();   // 无任何账户落盘
        // 合法两源 → 2 账户 + 各 1 条 enabled 规则
        var out = rig.auto().arenaBatchCreate(7, Map.of(
                "initial_cash", 1000000.0, "name_prefix", "第一期-",
                "sources", List.of(
                        Map.of("name", "双均线", "match_kind", "strategy", "match_id", "s1", "size_value", 10.0),
                        Map.of("match_kind", "rule", "match_id", "r9"))));
        List<?> created = (List<?>) out.get("created");
        assertThat(created).hasSize(2);
        var first = (Map<?, ?>) created.get(0);
        assertThat(String.valueOf(first.get("account"))).startsWith("arena_");
        assertThat(first.get("name")).isEqualTo("第一期-双均线");
        assertThat(rig.store().listAccounts(7)).hasSize(2);
        for (Map<String, Object> acc : rig.store().listAccounts(7)) {
            var rules = rig.auto().listRules(7, String.valueOf(acc.get("id")), true);
            assertThat(rules).hasSize(1);
            assertThat(rules.get(0).get("enabled")).isEqualTo(true);
        }
    }
}
