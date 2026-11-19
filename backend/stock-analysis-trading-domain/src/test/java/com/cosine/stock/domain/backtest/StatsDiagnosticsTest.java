package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M16-P1 交易细分诊断单测：四项统计的口径锁定（分解/连亏/月表/回撤段，
 * 含未恢复段）。合成数据直接断言，不起引擎。
 */
class StatsDiagnosticsTest {

    private TradeRecord trade(String symbol, LocalDate exitDate, double pnlPct,
                              double pnlAmount, String reason) {
        return new TradeRecord(symbol, symbol, exitDate.minusDays(5), exitDate,
                10.0, 10.0 * (1 + pnlPct), pnlPct, 5, reason,
                100.0, 1.0, 0.1, 1000.0, 1000.0 * (1 + pnlPct), pnlAmount,
                0.0, exitDate.minusDays(6), exitDate, 0, null, null);
    }

    private static SimResult.EquityPoint pt(String date, double value) {
        return new SimResult.EquityPoint(date, value, null, 1, null);
    }

    // ── exitReasonStats ─────────────────────────────────────────────

    @Test
    void exitReasonStatsGroupsByReasonWithWinRateAndSums() {
        List<TradeRecord> trades = List.of(
                trade("A", LocalDate.parse("2026-01-05"), -0.05, -50.0, ExitReasons.STOP_LOSS),
                trade("B", LocalDate.parse("2026-01-06"), 0.10, 100.0, ExitReasons.TAKE_PROFIT),
                trade("C", LocalDate.parse("2026-01-07"), 0.20, 200.0, ExitReasons.TAKE_PROFIT),
                trade("D", LocalDate.parse("2026-01-08"), 0.01, 10.0, ExitReasons.SIGNAL));
        List<SimStats.ExitReasonStat> stats = StatsDiagnostics.exitReasonStats(trades);
        assertThat(stats).hasSize(3);
        // 笔数降序（同数按理由名字典序）：take_profit(2) > end?无 → signal(1) / stop_loss(1)
        assertThat(stats.get(0).reason()).isEqualTo(ExitReasons.TAKE_PROFIT);
        assertThat(stats.get(0).count()).isEqualTo(2);
        assertThat(stats.get(0).winRate()).isEqualTo(1.0);
        assertThat(stats.get(0).totalPnlAmount()).isEqualTo(300.0);
        assertThat(stats.get(0).avgPnlPct()).isEqualTo(0.15);
        assertThat(stats.get(1).reason()).isEqualTo(ExitReasons.SIGNAL);
        assertThat(stats.get(2).reason()).isEqualTo(ExitReasons.STOP_LOSS);
        assertThat(stats.get(2).winRate()).isEqualTo(0.0);
    }

    @Test
    void exitReasonStatsEmptyTradesYieldsEmptyList() {
        assertThat(StatsDiagnostics.exitReasonStats(List.of())).isEmpty();
    }

    // ── maxConsecutiveLoss ──────────────────────────────────────────

    @Test
    void maxConsecutiveLossCountsByExitDateOrder() {
        List<TradeRecord> trades = List.of(
                trade("A", LocalDate.parse("2026-01-06"), -0.02, -20.0, ExitReasons.STOP_LOSS),
                trade("B", LocalDate.parse("2026-01-07"), 0.03, 30.0, ExitReasons.TAKE_PROFIT),
                trade("C", LocalDate.parse("2026-01-08"), -0.01, -10.0, ExitReasons.SIGNAL),
                trade("D", LocalDate.parse("2026-01-09"), -0.02, -20.0, ExitReasons.MAX_HOLD),
                trade("E", LocalDate.parse("2026-01-10"), -0.03, -30.0, ExitReasons.END),
                trade("F", LocalDate.parse("2026-01-11"), 0.01, 10.0, ExitReasons.SIGNAL));
        // 落账序 L W L L L W → 但按退出日排序后仍同序 → 最大连亏 = 3
        assertThat(StatsDiagnostics.maxConsecutiveLoss(trades)).isEqualTo(3L);
    }

    @Test
    void maxConsecutiveLossZeroPnlNotCountedAndEmptyYieldsZero() {
        List<TradeRecord> trades = List.of(
                trade("A", LocalDate.parse("2026-01-06"), 0.0, 0.0, ExitReasons.END),
                trade("B", LocalDate.parse("2026-01-07"), -0.01, -10.0, ExitReasons.STOP_LOSS));
        // 0 收益不算亏损：连亏在 -0.01 处仅 1
        assertThat(StatsDiagnostics.maxConsecutiveLoss(trades)).isEqualTo(1L);
        assertThat(StatsDiagnostics.maxConsecutiveLoss(List.of())).isEqualTo(0L);
    }

    // ── periodReturns ───────────────────────────────────────────────

    @Test
    void periodReturnsChainsMonthlyFromDailyDiff() {
        List<SimResult.EquityPoint> curve = List.of(
                pt("2026-01-02", 100.0),   // 首点不计
                pt("2026-01-03", 110.0),   // 1 月 +10%
                pt("2026-02-02", 99.0),    // 2 月 -10%
                pt("2026-02-03", 103.95),  // 2 月内 +5% → 复利 (0.9*1.05)-1 = -5.5%
                pt("2026-03-02", 108.0));  // 3 月
        List<SimStats.PeriodReturn> periods = StatsDiagnostics.periodReturns(curve);
        assertThat(periods).hasSize(3);
        assertThat(periods.get(0).period()).isEqualTo("2026-01");
        assertThat(periods.get(0).returnPct()).isEqualTo(0.10);
        assertThat(periods.get(1).period()).isEqualTo("2026-02");
        assertThat(periods.get(1).returnPct()).isEqualTo(-0.055);
    }

    @Test
    void periodReturnsNeedsTwoPoints() {
        assertThat(StatsDiagnostics.periodReturns(List.of(pt("2026-01-02", 100.0)))).isEmpty();
        assertThat(StatsDiagnostics.periodReturns(List.of())).isEmpty();
    }

    // ── drawdownSegments ────────────────────────────────────────────

    @Test
    void drawdownSegmentsCloseOnRecoveryAndMarkUnrecovered() {
        List<SimResult.EquityPoint> curve = List.of(
                pt("2026-01-02", 100.0),
                pt("2026-01-05", 110.0),   // 峰1
                pt("2026-01-10", 95.0),    // 谷1（深度 95/110-1）
                pt("2026-01-15", 110.0),   // 恢复 → 段1闭合；新峰
                pt("2026-01-20", 99.0),    // 段2谷（99/110-1）
                pt("2026-01-25", 105.0));  // 期末未恢复 → recovery=null
        List<SimStats.DrawdownSegment> segments = StatsDiagnostics.drawdownSegments(curve);
        assertThat(segments).hasSize(2);
        assertThat(segments.get(0).peakDate()).isEqualTo("2026-01-05");
        assertThat(segments.get(0).troughDate()).isEqualTo("2026-01-10");
        assertThat(segments.get(0).recoveryDate()).isEqualTo("2026-01-15");
        assertThat(segments.get(0).depthPct()).isCloseTo(-0.1364, org.assertj.core.data.Offset.offset(0.0001));
        assertThat(segments.get(1).peakDate()).isEqualTo("2026-01-15");
        assertThat(segments.get(1).recoveryDate()).isNull();
        assertThat(segments.get(1).depthPct()).isCloseTo(-0.10, org.assertj.core.data.Offset.offset(0.0001));
    }

    @Test
    void drawdownSegmentsMonotonicCurveYieldsNone() {
        List<SimResult.EquityPoint> curve = List.of(
                pt("2026-01-02", 100.0), pt("2026-01-03", 101.0), pt("2026-01-04", 102.0));
        assertThat(StatsDiagnostics.drawdownSegments(curve)).isEmpty();
    }
}
