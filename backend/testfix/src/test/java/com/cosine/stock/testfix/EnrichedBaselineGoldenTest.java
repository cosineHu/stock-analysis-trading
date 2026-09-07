package com.cosine.stock.testfix;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票01 首个 golden 测试：以 enriched 15 基础列的<b>直通</b>对拍验证 runner 自身。
 *
 * <p>「actual」= 期望 fixture 读出后原样回灌（恒等管道）——
 * 在真实 TSP 产物数据上端到端走通：列发现（15 列以期望 schema 为准）、
 * (symbol,date) 行键匹配、浮点容差、NaN/null 等价（quote_ts 全 null 形态天然覆盖）、
 * 可读差异报告（注入漂移必须能失败，证明对拍非空转）。
 */
class EnrichedBaselineGoldenTest {

    @Test
    void passthroughOfEnrichedBaselineColumnsValidatesHarnessEndToEnd() {
        GoldenTable expected = Fixtures.enrichedExpected();

        // 列发现锚点：期望表就是 TSP 落盘 15 列（ENRICHED_STORAGE_COLS 同序）
        assertThat(expected.columns())
                .containsExactlyElementsOf(Fixtures.ENRICHED_BASELINE_COLUMNS);
        // 种子规模锚点：~20 标的 × ≤250 交易日（spec 对拍 fixture 口径）
        assertThat(expected.keys().size()).isBetween(3000, 6000);

        GoldenTable actual = passthrough(expected);
        assertThatCode(() -> GoldenCompare.assertMatches(expected, actual))
                .doesNotThrowAnyException();
    }

    @Test
    void nanActualIsEquivalentToNullExpectedOnRealFixtureData() {
        GoldenTable expected = Fixtures.enrichedExpected();
        // quote_ts 在历史切片中全为 null——actual 注入 NaN 必须等价通过
        assertThat(expected.keys().stream()
                .allMatch(k -> expected.value(k, "quote_ts") == null)).isTrue();

        GoldenTable.Builder b = GoldenTable.builder(Fixtures.ENRICHED_BASELINE_COLUMNS);
        String probeKey = expected.keys().iterator().next();
        for (String key : expected.keys()) {
            Object[] values = new Object[15];
            for (int i = 0; i < 15; i++) {
                String col = Fixtures.ENRICHED_BASELINE_COLUMNS.get(i);
                values[i] = key.equals(probeKey) && "quote_ts".equals(col)
                        ? Double.NaN
                        : expected.value(key, col);
            }
            b.row(key, values);
        }
        assertThatCode(() -> GoldenCompare.assertMatches(expected, b.build()))
                .doesNotThrowAnyException();
    }

    @Test
    void detectsInjectedDriftBeyondTolerance() {
        GoldenTable expected = Fixtures.enrichedExpected();
        String probeKey = expected.keys().iterator().next();

        GoldenTable.Builder b = GoldenTable.builder(Fixtures.ENRICHED_BASELINE_COLUMNS);
        for (String key : expected.keys()) {
            Object[] values = new Object[15];
            for (int i = 0; i < 15; i++) {
                String col = Fixtures.ENRICHED_BASELINE_COLUMNS.get(i);
                values[i] = "close".equals(col) && key.equals(probeKey)
                        ? ((Number) expected.value(key, col)).doubleValue() * 1.0001
                        : expected.value(key, col);
            }
            b.row(key, values);
        }

        assertThatThrownBy(() -> GoldenCompare.assertMatches(expected, b.build()))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("close")
                .hasMessageContaining("expected=")
                .hasMessageContaining("actual=")
                .hasMessageContaining("delta=");
    }

    /** 恒等「管道」：行→行、值→值原样搬运（比对机制本身是被测对象）。 */
    private static GoldenTable passthrough(GoldenTable source) {
        List<String> cols = source.columns();
        GoldenTable.Builder b = GoldenTable.builder(cols);
        for (String key : Set.copyOf(source.keys())) {
            Object[] values = new Object[cols.size()];
            for (int i = 0; i < cols.size(); i++) {
                values[i] = source.value(key, cols.get(i));
            }
            b.row(key, values);
        }
        return b.build();
    }
}
