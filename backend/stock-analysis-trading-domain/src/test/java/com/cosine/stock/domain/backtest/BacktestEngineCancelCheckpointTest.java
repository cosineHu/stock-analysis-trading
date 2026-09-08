package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 引擎循环检查点语义（票 M4-03 可中断注册表的引擎侧证据）：
 * portfolio 逐日循环在 {@code timeId % 20 == 0} 处查 cancel/报进度——
 * cancel 置位后在下一检查点退出（部分曲线为终态）、进度回调 day 单调。
 */
class BacktestEngineCancelCheckpointTest {

    /** 60 交易日 × 1 标的面板（首日入场信号，引擎全程持仓到末日）。 */
    private static MarketMatrix matrix(int days) {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        LocalDate date = LocalDate.of(2025, 6, 2);
        for (int i = 0; i < days; i++) {
            double close = 10.0 + i * 0.1;
            builder.addRow("A.SZ", date.plusDays(i), close, close + 0.05, close - 0.05,
                    close, 1_000_000.0, 0.0, "甲", false, false,
                    i == 0, false);
        }
        return MarketMatrixBuilder.build(builder.build(), 0, 0);
    }

    @Test
    void cancelBreaksAtNextCheckpoint() {
        // 检查点 = timeId 0/20/40（60 日轴）：cancel 第 3 次检查（timeId 40）置位
        // → 循环即退 → 曲线恰 40 点（timeId 0..39），无末日 end 平仓成交
        AtomicInteger checks = new AtomicInteger();
        SimResult result = new BacktestEngine().simulateMarketMatrix(matrix(60),
                MatcherConfig.defaults(), SimulationOptions.DEFAULT, null,
                () -> checks.incrementAndGet() >= 3);
        assertThat(checks.get()).isEqualTo(3);
        assertThat(result.equityCurve()).hasSize(40);
        assertThat(result.trades()).isEmpty(); // 未走到末日 end → 无平仓逐笔
    }

    @Test
    void progressFiresEveryTwentyDaysWithMonotonicDay() {
        List<int[]> points = new ArrayList<>();
        List<String> dates = new ArrayList<>();
        SimResult result = new BacktestEngine().simulateMarketMatrix(matrix(60),
                MatcherConfig.defaults(), SimulationOptions.DEFAULT,
                (day, total, date, equity) -> {
                    points.add(new int[] {day, total});
                    dates.add(date);
                }, null);
        // 检查点 timeId 0/20/40 → day 1/21/41，total = 60（day 单调且约每 20 交易日一报）
        assertThat(points).hasSize(3);
        assertThat(points.get(0)[0]).isEqualTo(1);
        assertThat(points.get(1)[0]).isEqualTo(21);
        assertThat(points.get(2)[0]).isEqualTo(41);
        assertThat(points).allSatisfy(p -> assertThat(p[1]).isEqualTo(60));
        assertThat(dates.get(0)).isEqualTo("2025-06-02");
        // 无 cancel → 全程跑完，曲线 60 点
        assertThat(result.equityCurve()).hasSize(60);
    }

    @Test
    void cancelledBeforeStartProducesEmptyRun() {
        SimResult result = new BacktestEngine().simulateMarketMatrix(matrix(60),
                MatcherConfig.defaults(), SimulationOptions.DEFAULT, null, () -> true);
        // 首个检查点即退 → 零曲线零成交（部分结果即终态，编排层转「回测已取消」）
        assertThat(result.equityCurve()).isEmpty();
        assertThat(result.trades()).isEmpty();
    }
}
