package com.cosine.stock.app.backtest;

import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 后复权两把标尺（M150，上游 {@code BackwardAdjustment} 的 total/cum 对偶）：
 * {@code total = ∏ 事件因子}（常数缩放），{@code scale(t) = total × forwardFactor(t)}
 * （累计因子，交易所口径 = 面板价 ÷ scale）。
 */
class BackwardAdjustmentFactorsTest {

    private static final String SYMBOL = "600519.SH";
    private static final LocalDate D1 = LocalDate.of(2026, 6, 1);
    private static final LocalDate D2 = LocalDate.of(2026, 6, 10);   // 除权日（事件当日不缩）
    private static final LocalDate D3 = LocalDate.of(2026, 6, 20);

    @TempDir
    Path tempDir;

    private BackwardAdjustmentFactors factors() {
        String root = tempDir.toString();
        return new BackwardAdjustmentFactors(
                new ParquetAdjFactorRepository(root),
                new ParquetAdjFactorRepository(root, "adj_factor_etf"));
    }

    private void seedEvents() {
        new ParquetAdjFactorRepository(tempDir.toString()).upsert(List.of(
                new AdjustmentFactor(SYMBOL, D2, 1.25),
                new AdjustmentFactor(SYMBOL, D3, 2.0)));
    }

    @Test
    void totalIsProductOfAllEventFactors() {
        seedEvents();
        var snapshot = factors().load("stock");
        assertThat(snapshot.total(SYMBOL)).isCloseTo(2.5, within(1e-12));
        // 无事件标的：恒等（上游 by_symbol.get(symbol, 1.0) 同义）
        assertThat(snapshot.total("000001.SZ")).isEqualTo(1.0);
    }

    @Test
    void scaleIsCumulativeThroughDate() {
        seedEvents();
        var snapshot = factors().load("stock");
        // D1：无事件 ≤ D1 → cum = 1；D2：含 D2 事件 → 1.25；D3：1.25×2.0
        assertThat(snapshot.scale(SYMBOL, D1)).isCloseTo(1.0, within(1e-12));
        assertThat(snapshot.scale(SYMBOL, D2)).isCloseTo(1.25, within(1e-12));
        assertThat(snapshot.scale(SYMBOL, D3)).isCloseTo(2.5, within(1e-12));
        // 事件之间的日子沿用前一档
        assertThat(snapshot.scale(SYMBOL, D2.plusDays(1))).isCloseTo(1.25, within(1e-12));
        // 无事件标的：恒 1
        assertThat(snapshot.scale("000001.SZ", D3)).isEqualTo(1.0);
    }

    @Test
    void hfqPriceDividedByScaleRecoversRawPrice() {
        seedEvents();
        var snapshot = factors().load("stock");
        double total = snapshot.total(SYMBOL);
        // 三条恒等式：qfq = raw×cum/total；hfq = qfq×total；hfq/cum = raw
        double rawAtD1 = 250.0;
        double qfqAtD1 = rawAtD1 * snapshot.scale(SYMBOL, D1) / total;
        double hfqAtD1 = qfqAtD1 * total;
        assertThat(hfqAtD1 / snapshot.scale(SYMBOL, D1)).isCloseTo(rawAtD1, within(1e-9));
        // 最新日 cum == total → 后复权价 ÷ scale == qfq（交易所即是前复权基准）
        double rawAtD3 = 200.0;
        double qfqAtD3 = rawAtD3 * snapshot.scale(SYMBOL, D3) / total;
        assertThat(qfqAtD3).isCloseTo(rawAtD3, within(1e-9));
        assertThat(qfqAtD3 * total / snapshot.scale(SYMBOL, D3))
                .isCloseTo(rawAtD3, within(1e-9));
    }

    @Test
    void emptyFactorTableKeepsIdentity() {
        var snapshot = factors().load("stock");
        assertThat(snapshot.empty()).isTrue();
        assertThat(snapshot.total(SYMBOL)).isEqualTo(1.0);
        assertThat(snapshot.scale(SYMBOL, D1)).isEqualTo(1.0);
    }
}
