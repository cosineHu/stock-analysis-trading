package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.TestBars;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 逼近涨停真假分支（票 M2-06 AC2；语义 = builtin/near_limit_up.py + PriceLimits
 * 生效涨跌幅口径：主板 10%/ST 历史 5%/创业板 20%/北交所 30%）。
 */
class NearLimitUpStrategyTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final NearLimitUpStrategy strategy = new NearLimitUpStrategy();

    private StrategyWindow window(String symbol, String name, Double change) {
        return new StrategyWindow(symbol, name, List.of(
                TestBars.bar(symbol, D0).close(10).ma20(10.0).build(),
                TestBars.bar(symbol, D0.plusDays(1)).close(10.8).ma20(10.0)
                        .changePct(change).build()));
    }

    @Test
    void mainBoardNearLimitHits() {
        // 主板 10% − 3% = 7%：change 8% ≥ 7% 且 > 7%
        StrategySignal s = strategy.evaluate(window("600000.SH", "浦发银行", 0.08),
                TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void belowGapOrBelowChangeBlocks() {
        // change 6%：> min_change(7%) 不成立
        assertThat(strategy.evaluate(window("600000.SH", "浦发银行", 0.06),
                TestBars.defaults(strategy)).hit()).isFalse();
        // 创业板 20% − 3% = 17%：change 10% 距涨停空间过远
        assertThat(strategy.evaluate(window("300750.SZ", "宁德时代", 0.10),
                TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void stLegacyLimitWidensWindowWhenChangeFilterOff() {
        // 主板 ST 历史 5%：gap = 5% − 3% = 2% → change 3% 命中（需关闭 7% 涨幅过滤）
        Map<String, Object> raw = new HashMap<>();
        raw.put("use_change_filter", false);
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), raw);
        assertThat(strategy.evaluate(window("600735.SH", "ST新华锦", 0.03), p).hit()).isTrue();
        // 同参数非 ST 主板：5%… 非ST 10%−3%=7% → 3% 不中
        assertThat(strategy.evaluate(window("600036.SH", "招商银行", 0.03), p).hit()).isFalse();
    }

    @Test
    void beijingBoardRequiresLargeChange() {
        // 北交所 30% − 3% = 27%：change 20% 不中
        assertThat(strategy.evaluate(window("920992.BJ", "中科美菱", 0.20),
                TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void ma20BreakdownExits() {
        StrategyWindow w = TestBars.window("600000.SH", List.of(
                TestBars.bar("600000.SH", D0).close(10.5).ma20(10.0).build(),
                TestBars.bar("600000.SH", D0.plusDays(1)).close(9.5).ma20(10.0).build()));
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).exit()).isTrue();
    }
}
