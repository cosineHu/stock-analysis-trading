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
 * 均线回踩反弹 / 缩量回踩真假分支（票 M2-06 AC2；语义 =
 * builtin/pullback_ma20_bounce.py、builtin/pullback_to_support.py——同族 MA20
 * 附近低吸策略，注意两者 proximity 口径不同：%/100 vs 小数）。
 */
class PullbackFamilyStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final PullbackMa20BounceStrategy bounce = new PullbackMa20BounceStrategy();
    private final PullbackToSupportStrategy support = new PullbackToSupportStrategy();

    /** 21 根缓涨 bar + 今日 ma5/ma20/ma60/量比/涨幅注入。 */
    private StrategyWindow window(double close, double ma5, double ma20, double ma60,
                                  Double volRatio, Double change) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i <= 21; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.0 + i * 0.02).build());
        }
        bars.set(21, TestBars.bar(SYM, D0.plusDays(21)).close(close)
                .trend(ma5, 0.0, ma20, ma60, volRatio, change).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void pullbackMa20BounceHits() {
        // close 10.15 ∈ ma20±2% = (9.8, 10.2)；ma5 10.3 > ma20 10 > ma60 9.5；涨幅 +0.5%
        StrategySignal s = bounce.evaluate(window(10.15, 10.3, 10.0, 9.5, 1.0, 0.005),
                TestBars.defaults(bounce));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void pullbackMa20BounceGates() {
        assertThat(bounce.evaluate(window(10.3, 10.3, 10.0, 9.5, 1.0, 0.005),
                TestBars.defaults(bounce)).hit()).isFalse();   // 偏离 ≥2%
        assertThat(bounce.evaluate(window(10.15, 9.9, 10.0, 9.5, 1.0, 0.005),
                TestBars.defaults(bounce)).hit()).isFalse();   // ma5 < ma20
        assertThat(bounce.evaluate(window(10.15, 10.3, 10.0, 9.5, 1.0, -0.01),
                TestBars.defaults(bounce)).hit()).isFalse();   // 当日下跌
    }

    @Test
    void pullbackToSupportHits() {
        // proximity=0.02 小数口径：(9.8, 10.2) 内 + 量比 0.7 < 0.8 缩量 + ma60 上方 + 动量正
        StrategySignal s = support.evaluate(window(10.1, 10.3, 10.0, 9.5, 0.7, 0.005),
                TestBars.defaults(support));
        assertThat(s.hit()).isTrue();
    }

    @Test
    void pullbackToSupportGates() {
        assertThat(support.evaluate(window(10.1, 10.3, 10.0, 9.5, 0.9, 0.005),
                TestBars.defaults(support)).hit()).isFalse();   // 量比 0.9 ≥ 0.8 非缩量
        assertThat(support.evaluate(window(10.4, 10.3, 10.0, 9.5, 0.7, 0.005),
                TestBars.defaults(support)).hit()).isFalse();   // 偏离 ≥2%
        assertThat(support.evaluate(window(10.1, 10.3, 10.0, 10.2, 0.7, 0.005),
                TestBars.defaults(support)).hit()).isFalse();   // 收盘 < ma60
    }

    @Test
    void momentumAndProximityToggles() {
        // 21 根缓跌 bar → momentum20 < 0：support 关闭动量门后命中
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i <= 21; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.5 - i * 0.02).build());
        }
        bars.set(21, TestBars.bar(SYM, D0.plusDays(21)).close(10.1)
                .trend(10.3, 0.0, 10.0, 9.5, 0.7, 0.005).build());
        StrategyWindow w = TestBars.window(SYM, bars);
        assertThat(support.evaluate(w, TestBars.defaults(support)).hit()).isFalse();
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_positive_momentum", false);
        assertThat(support.evaluate(w, StrategyParams.of(support.paramsSchema(), raw)).hit())
                .isTrue();

        // bounce 关闭均线排列门
        Map<String, Object> noAlign = new HashMap<>();
        noAlign.put("require_ma_alignment", false);
        assertThat(bounce.evaluate(window(10.15, 9.9, 10.0, 9.5, 1.0, 0.005),
                StrategyParams.of(bounce.paramsSchema(), noAlign)).hit()).isTrue();
    }

    @Test
    void ma20BreakdownExits() {
        var w = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(10.5).trend(10.6, 0.0, 10.0, 9.5, 1.0, 0.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9.5)
                        .trend(10.6, 0.0, 10.0, 9.5, 1.0, -0.01).build()));
        assertThat(bounce.evaluate(w, TestBars.defaults(bounce)).exit()).isTrue();
        assertThat(support.evaluate(w, TestBars.defaults(support)).exit()).isTrue();
    }
}
