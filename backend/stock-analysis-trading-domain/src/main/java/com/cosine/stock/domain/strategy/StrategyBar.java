package com.cosine.stock.domain.strategy;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;

import java.time.LocalDate;
import java.util.Objects;

/**
 * 策略单日 bar（票 M2-06）：enriched 15 列行 + 两族计算态指标单日值。
 *
 * <p>即 TSP matrix_native 策略在 (time, asset) 格上可见的数据切片：基础 OHLCV/
 * raw_close/turnover_rate/consecutive_* 来自 enriched 落盘列（field_columns 直通），
 * ma/变更率/振荡波动族来自计算态指标列（TSP 侧经 compute_indicators 面板列或
 * matrix_feature 即时计算；本侧由窗口构造方注入，策略只读）。
 *
 * @param enriched   enriched 15 列行（OHLC 前复权、volume/amount、raw_close、
 *                   turnover_rate、连板/连跌计数）
 * @param trend      趋势/基础族（ma5..ma60、vol_ma5、vol_ratio_5d、change_pct），可 null
 * @param oscillator 振荡/波动族（macd/rsi/boll/kdj/atr），可 null
 */
public record StrategyBar(
        EnrichedRow enriched,
        TrendBasicIndicators trend,
        OscillatorVolatilityIndicators oscillator) {

    public StrategyBar {
        Objects.requireNonNull(enriched, "enriched");
    }

    public String symbol() {
        return enriched.symbol();
    }

    public LocalDate date() {
        return enriched.date();
    }

    /** 前复权开盘价。 */
    public double open() {
        return enriched.open();
    }

    public double high() {
        return enriched.high();
    }

    public double low() {
        return enriched.low();
    }

    /** 前复权收盘价。 */
    public double close() {
        return enriched.close();
    }

    /** 成交量（未披露 → null，禁止补零）。 */
    public Double volume() {
        return enriched.volume();
    }

    /** 成交额（未披露 → null）。 */
    public Double amount() {
        return enriched.amount();
    }

    /** 未复权收盘。 */
    public double rawClose() {
        return enriched.rawClose();
    }

    /** 换手率%（enriched 存储列；未接线/未披露 → null）。 */
    public Double turnoverRate() {
        return enriched.turnoverRate();
    }

    public long consecutiveLimitUps() {
        return enriched.consecutiveLimitUps();
    }

    public long consecutiveLimitDowns() {
        return enriched.consecutiveLimitDowns();
    }

    /**
     * 涨停锁板布尔（TSP matrix.limit_up_locked ⟵ panel signal_limit_up 列）。
     * 连板计数当日 &gt; 0 ⟺ 当日触发涨停信号（计数触板 +1 / 未触清零，逐行等价）。
     */
    public boolean limitUpLocked() {
        return enriched.consecutiveLimitUps() > 0;
    }

    /** 跌停锁板布尔（signal_limit_down，同上等价）。 */
    public boolean limitDownLocked() {
        return enriched.consecutiveLimitDowns() > 0;
    }

    public Double ma5() {
        return trend == null ? null : trend.ma5();
    }

    public Double ma10() {
        return trend == null ? null : trend.ma10();
    }

    public Double ma20() {
        return trend == null ? null : trend.ma20();
    }

    public Double ma30() {
        return trend == null ? null : trend.ma30();
    }

    public Double ma60() {
        return trend == null ? null : trend.ma60();
    }

    public Double volMa5() {
        return trend == null ? null : trend.volMa5();
    }

    public Double volRatio5d() {
        return trend == null ? null : trend.volRatio5d();
    }

    public Double changePct() {
        return trend == null ? null : trend.changePct();
    }

    public Double macdDif() {
        return oscillator == null ? null : oscillator.macdDif();
    }

    public Double macdDea() {
        return oscillator == null ? null : oscillator.macdDea();
    }

    public Double macdHist() {
        return oscillator == null ? null : oscillator.macdHist();
    }

    public Double rsi6() {
        return oscillator == null ? null : oscillator.rsi6();
    }

    public Double rsi14() {
        return oscillator == null ? null : oscillator.rsi14();
    }

    public Double rsi24() {
        return oscillator == null ? null : oscillator.rsi24();
    }

    public Double bollUpper() {
        return oscillator == null ? null : oscillator.bollUpper();
    }

    public Double bollLower() {
        return oscillator == null ? null : oscillator.bollLower();
    }

    public Double kdjK() {
        return oscillator == null ? null : oscillator.kdjK();
    }

    public Double kdjD() {
        return oscillator == null ? null : oscillator.kdjD();
    }

    public Double kdjJ() {
        return oscillator == null ? null : oscillator.kdjJ();
    }

    public Double atr14() {
        return oscillator == null ? null : oscillator.atr14();
    }
}
