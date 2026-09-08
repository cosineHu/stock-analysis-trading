package com.cosine.stock.app.factor;

import com.cosine.stock.app.screener.ScreenerFields;
import com.cosine.stock.domain.factor.FactorInputs;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.indicator.DerivedIndicators;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.strategy.StrategyBar;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 因子面板构建单测（票 M4-05）：列集边界（{@link FactorInputs#PANEL_COLUMNS}
 * 与 {@link ScreenerFields#barColumns()} 逐列一致——两侧漂移即报警）+ 构建
 * 正确性（ScreenerFields 同源取数、行序 (symbol,date) 升序、turnover_rate
 * 不入面板——数据面未接线的 fail-closed 语义）。
 */
class FactorPanelBuilderTest {

    @Test
    void panelColumnListMirrorsScreenerFieldsOrder() {
        // 定义序漂移报警：ScreenerFields 追加/重排列时此处先红（同步 FactorInputs）
        assertThat(FactorInputs.PANEL_COLUMNS)
                .containsExactlyElementsOf(ScreenerFields.barColumns());
    }

    @Test
    void buildResolvesColumnsViaScreenerFieldsAndSkipsTurnoverRate() {
        Map<String, List<StrategyBar>> windows = new TreeMap<>();
        windows.put("000001.SZ", List.of(
                bar("000001.SZ", d(1), 10.0, 1_000.0, 50.0, 2.0),
                bar("000001.SZ", d(2), 11.0, 1_100.0, 55.0, 2.1)));
        windows.put("600000.SH", List.of(
                bar("600000.SH", d(1), 20.0, 2_000.0, 60.0, 3.0),
                bar("600000.SH", d(2), Double.NaN, 2_100.0, 65.0, 3.1)));

        FactorMatrix matrix = FactorPanelBuilder.build(windows);

        assertThat(matrix.rowCount()).isEqualTo(4);
        assertThat(matrix.segmentCount()).isEqualTo(2);
        assertThat(matrix.symbol(0)).isEqualTo("000001.SZ");
        assertThat(matrix.symbol(2)).isEqualTo("600000.SH");

        // ScreenerFields 同源取数（close/trend.ma5 透传）
        double[] close = matrix.column("close");
        assertThat(close).containsExactly(10.0, 11.0, 20.0, Double.NaN);
        double[] ma5 = matrix.column("ma5");
        assertThat(ma5).containsExactly(50.0, 55.0, 60.0, 65.0);
        double[] momentum = matrix.column("momentum_5d");
        assertThat(momentum).containsExactly(2.0, 2.1, 3.0, 3.1);

        // turnover_rate 不入面板（数据面未接线——即便 bar 携带值也不入列）
        assertThat(matrix.hasColumn("turnover_rate")).isFalse();
        assertThat(FactorInputs.AVAILABLE_COLUMNS).doesNotContain("turnover_rate");
        // 财务 PIT 列同样不在面板
        assertThat(matrix.hasColumn("pb_latest")).isFalse();
    }

    @Test
    void emptyWindowsYieldEmptyPanel() {
        assertThat(FactorPanelBuilder.build(Map.of()).rowCount()).isZero();
    }

    // ---------------------------------------------------------------- 辅助

    private static LocalDate d(int day) {
        return LocalDate.of(2026, 1, day);
    }

    /** 最小 StrategyBar：enriched（close/volume/turnover_rate）+ trend/derived 存根。 */
    private static StrategyBar bar(String symbol, LocalDate date, double close, double volume,
                                   double ma5, double momentum5d) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01, close * 0.99,
                close, Double.isNaN(volume) ? null : volume,
                Double.isNaN(volume) ? null : volume * close);
        EnrichedRow enriched = EnrichedRow.builder(raw, raw)
                .streaks(new LimitStreak(0, 0))
                .turnoverRate(Double.isNaN(close) ? null : 5.0)
                .build();
        return new StrategyBar(enriched,
                stubTrend(ma5),
                null,
                stubDerived(momentum5d, Double.isNaN(close) ? null : close * 0.995));
    }

    private static TrendBasicIndicators stubTrend(double ma5) {
        return new TrendBasicIndicators(ma5, null, null, null, null,
                null, null, Double.isNaN(ma5) ? null : ma5 / 100);
    }

    private static DerivedIndicators stubDerived(Double momentum5d, Double prevClose) {
        return new DerivedIndicators(momentum5d, null, null, null, null,
                null, null, null, null, null,
                null, null, prevClose, null, null, null);
    }
}
