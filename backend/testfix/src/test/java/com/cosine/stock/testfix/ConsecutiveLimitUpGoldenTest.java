package com.cosine.stock.testfix;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票01 实逻辑 golden：M1 涨跌停口径（PriceLimits）重推导 TSP enriched 的
 * consecutive_limit_ups / consecutive_limit_downs 两列。
 *
 * <p>推导口径 = TSP pipeline.compute_limit_signals 的读取侧镜像
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline e9359c4fa77e）：
 * <ul>
 *   <li>昨参考价：复权比（close/raw_close）相对前日变化 &gt; 1e-6 即除权日，
 *       用「前复权昨收」，否则原始昨收（交易所涨跌停基准价，避免复权浮点噪声）；</li>
 *   <li>生效涨跌幅：PriceLimits.priceLimitPct（主板 10% / 创业板+科创板 20% / 北交所 30%，
 *       主板 ST 在 2026-07-06 前为 5% 历史口径）；ST 标记取 instruments 当前名称回溯
 *       全历史——与 TSP 以 instruments 快照名称回溯的近似同口径；</li>
 *   <li>触板判定：raw_close ≥ 涨停价 − 0.005（或 ≤ 跌停价 + 0.005），首行无昨收不计；</li>
 *   <li>连板计数：触板日 +1，未触板清零（cum_sum 分组技巧的标量等价形式）。</li>
 * </ul>
 *
 * <p><b>窗口头部继承段</b>：TSP 的计数状态自标的全历史推进，窗口首行的连板可能继承
 * 窗口前的进行中连板段，无法由窗口内数据推导——每标的自期望列首个 0 值行起才参与比对
 * （0 = 当日未触板，计数状态已在窗口内重置；种子 20 标的验证均自首行即 0）。
 * 种子含 ST 5% 连板（*ST中迪 22 天）、非 ST 14/16 天连板、北交所 30% 口径。
 */
class ConsecutiveLimitUpGoldenTest {

    /** TSP compute_limit_signals 的触板容差与除权比变化阈值。 */
    private static final double TOUCH_TOLERANCE = 0.005;
    private static final double ADJ_RATIO_CHANGE_EPS = 1e-6;

    static GoldenTable expected;
    static List<KlineRow> rawRows;
    static List<AdjustmentFactor> factors;
    static Map<String, String> names;

    @BeforeAll
    static void load() {
        expected = Fixtures.enrichedExpected();
        rawRows = Fixtures.seedKline();
        factors = Fixtures.adjFactors();
        names = Fixtures.instrumentNames();
    }

    @Test
    void consecutiveLimitUpAndDownCountsMatchTspEnriched() {
        Map<String, List<KlineRow>> bySymbol = new HashMap<>();
        for (KlineRow row : rawRows) {
            bySymbol.computeIfAbsent(row.symbol(), s -> new ArrayList<>()).add(row);
        }
        Map<String, List<AdjustmentFactor>> factorsBySymbol = new HashMap<>();
        for (AdjustmentFactor f : factors) {
            factorsBySymbol.computeIfAbsent(f.symbol(), s -> new ArrayList<>()).add(f);
        }

        GoldenTable.Builder actual = GoldenTable.builder(
                "symbol", "date", "consecutive_limit_ups", "consecutive_limit_downs");
        Set<String> comparedKeys = new LinkedHashSet<>();
        for (Map.Entry<String, List<KlineRow>> e : bySymbol.entrySet()) {
            String symbol = e.getKey();
            List<KlineRow> rows = e.getValue();   // seedKline 已按 date 升序
            boolean isSt = PriceLimits.isRiskWarningName(names.get(symbol));
            List<AdjustmentFactor> symFactors =
                    factorsBySymbol.getOrDefault(symbol, List.of());

            int upStreak = 0;
            int downStreak = 0;
            boolean upComparable = false;
            boolean downComparable = false;
            for (int i = 0; i < rows.size(); i++) {
                KlineRow row = rows.get(i);
                boolean signalUp = false;
                boolean signalDown = false;
                if (i > 0) {
                    KlineRow prev = rows.get(i - 1);
                    double kToday = ForwardAdjustmentCalculator.forwardFactor(
                            symFactors, row.date());
                    double kPrev = ForwardAdjustmentCalculator.forwardFactor(
                            symFactors, prev.date());
                    // 除权日（复权比跳变）用前复权昨收作参考价，否则原始昨收
                    double prevRef = Math.abs(kToday - kPrev) > ADJ_RATIO_CHANGE_EPS
                            ? prev.close() * kPrev
                            : prev.close();
                    if (prevRef > 0 && row.close() > 0) {
                        double pct = PriceLimits.priceLimitPct(symbol, row.date(), isSt);
                        double limitUp = PriceLimits.limitPrice(prevRef, pct, true);
                        double limitDown = PriceLimits.limitPrice(prevRef, pct, false);
                        signalUp = row.close() >= limitUp - TOUCH_TOLERANCE;
                        signalDown = row.close() <= limitDown + TOUCH_TOLERANCE;
                    }
                }
                upStreak = signalUp ? upStreak + 1 : 0;
                downStreak = signalDown ? downStreak + 1 : 0;

                String key = Fixtures.key(symbol, row.date());
                // 窗口头部继承段：自期望列首个 0 值行起可比（up/down 各自判定）
                if (((Number) expected.value(key, "consecutive_limit_ups")).longValue() == 0) {
                    upComparable = true;
                }
                if (((Number) expected.value(key, "consecutive_limit_downs")).longValue() == 0) {
                    downComparable = true;
                }
                if (upComparable && downComparable) {
                    actual.row(key, symbol, row.date(), (long) upStreak, (long) downStreak);
                    comparedKeys.add(key);
                }
            }
        }

        // 覆盖锚点：除窗口头部继承段外全量比对，且种子确有连板形态（非空转）
        assertThat(comparedKeys.size()).isGreaterThan(expected.rowCount() - 40);
        long expectedUpDays = expected.keys().stream()
                .filter(k -> ((Number) expected.value(k, "consecutive_limit_ups")).longValue() > 0)
                .count();
        assertThat(expectedUpDays).isGreaterThan(50);

        GoldenCompare.assertMatches(
                expected.select("symbol", "date", "consecutive_limit_ups", "consecutive_limit_downs")
                        .retainKeys(comparedKeys),
                actual.build());
    }

    /** ST 历史口径窗口确被种子行使（主板 ST 5% 段在 2026-07-06 之前）。 */
    @Test
    void seedCoversStLegacyLimitWindow() {
        LocalDate windowFirst = rawRows.get(0).date();
        assertThat(windowFirst).isBefore(PriceLimits.MAIN_BOARD_ST_LIMIT_CHANGE_DATE);
        assertThat(names.keySet().stream()
                .filter(s -> PriceLimits.isRiskWarningName(names.get(s)))
                .map(s -> s.startsWith("60") || s.startsWith("00") ? s : null)
                .filter(java.util.Objects::nonNull)
                .count()).isGreaterThanOrEqualTo(3);
    }
}
