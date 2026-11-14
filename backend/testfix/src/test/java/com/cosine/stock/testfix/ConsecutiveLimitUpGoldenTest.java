package com.cosine.stock.testfix;

import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.indicator.LimitStreakCalculator;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票01 实逻辑 golden：M1 涨跌停口径重推导 TSP enriched 的
 * consecutive_limit_ups / consecutive_limit_downs 两列。
 *
 * <p>推导逻辑自票 M2-02 上收为 domain 纯类
 * {@link LimitStreakCalculator}（口径 = TSP pipeline.compute_limit_signals
 * 读取侧镜像：除权日参考价切换、±0.005 触板容差、主板 ST 5% 历史口径——
 * 详见该类 javadoc；external/tick-stock-panel/backend/app/indicators/pipeline.py，
 * baseline e9359c4fa77e）。本测试只保留 golden 编排：
 * seed 原始日K + adj_factor + instruments 名称（ST 标记）→ 逐 symbol 推导 →
 * 与 TSP 落盘列比对。
 *
 * <p><b>窗口头部继承段</b>：TSP 的计数状态自标的全历史推进，窗口首行的连板可能继承
 * 窗口前的进行中连板段，无法由窗口内数据推导——每标的自期望列首个 0 值行起才参与比对
 * （0 = 当日未触板，计数状态已在窗口内重置；种子 20 标的验证均自首行即 0）。
 * 种子含 ST 5% 连板（*ST中迪 22 天）、非 ST 14/16 天连板、北交所 30% 口径。
 */
class ConsecutiveLimitUpGoldenTest {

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
            List<LimitStreak> streaks = LimitStreakCalculator.streaks(
                    rows, factorsBySymbol.getOrDefault(symbol, List.of()), isSt);

            boolean upComparable = false;
            boolean downComparable = false;
            for (int i = 0; i < rows.size(); i++) {
                KlineRow row = rows.get(i);
                String key = Fixtures.key(symbol, row.date());
                // 窗口头部继承段：自期望列首个 0 值行起可比（up/down 各自判定）
                if (((Number) expected.value(key, "consecutive_limit_ups")).longValue() == 0) {
                    upComparable = true;
                }
                if (((Number) expected.value(key, "consecutive_limit_downs")).longValue() == 0) {
                    downComparable = true;
                }
                if (upComparable && downComparable) {
                    actual.row(key, symbol, row.date(),
                            (long) streaks.get(i).ups(), (long) streaks.get(i).downs());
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
                .filter(Objects::nonNull)
                .count()).isGreaterThanOrEqualTo(3);
    }
}
