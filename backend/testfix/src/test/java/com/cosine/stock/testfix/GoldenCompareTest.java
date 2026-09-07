package com.cosine.stock.testfix;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票01：golden 比对 runner 的规则单元测试（合成小表，规则先于 golden 数据落地）。
 * 覆盖：列发现（以期望表 schema 为准）、行键覆盖、浮点相对容差、
 * NaN/null/缺失值语义等价、可读差异报告、容差可配（system property）。
 */
class GoldenCompareTest {

    @AfterEach
    void resetTolerance() {
        System.clearProperty("testfix.golden.tolerance");
    }

    private static GoldenTable.Builder base() {
        return GoldenTable.builder("symbol", "date", "close", "turnover_rate", "streak");
    }

    private static String key(String symbol, String date) {
        return symbol + "|" + date;
    }

    @Test
    void identicalTablesPass() {
        GoldenTable.Builder b = base()
                .row(key("600519.SH", "2026-01-05"), "600519.SH", LocalDate.parse("2026-01-05"),
                        1501.20, 0.35, 0L)
                .row(key("000609.SZ", "2026-03-02"), "000609.SZ", LocalDate.parse("2026-03-02"),
                        3.51, null, 22L);
        GoldenCompare.assertMatches(b.build(), b.build());
    }

    @Test
    void valuesWithinRelativeTolerancePass() {
        GoldenTable.Builder b = base()
                .row(key("600519.SH", "2026-01-05"), "600519.SH", LocalDate.parse("2026-01-05"),
                        1501.20, 0.35, 0L);
        GoldenTable actual = base()
                .row(key("600519.SH", "2026-01-05"), "600519.SH", LocalDate.parse("2026-01-05"),
                        1501.20 * (1 + 5e-12), 0.35 * (1 - 5e-12), 0L)
                .build();
        assertThatCode(() -> GoldenCompare.assertMatches(b.build(), actual))
                .doesNotThrowAnyException();
    }

    @Test
    void driftBeyondToleranceFailsWithReadableReport() {
        GoldenTable expected = base()
                .row(key("600519.SH", "2026-01-05"), "600519.SH", LocalDate.parse("2026-01-05"),
                        1501.20, 0.35, 0L)
                .build();
        GoldenTable actual = base()
                .row(key("600519.SH", "2026-01-05"), "600519.SH", LocalDate.parse("2026-01-05"),
                        1501.35, 0.35, 0L)
                .build();
        assertThatThrownBy(() -> GoldenCompare.assertMatches(expected, actual))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("close")                       // 列名
                .hasMessageContaining("600519.SH")                   // 行键
                .hasMessageContaining("2026-01-05")
                .hasMessageContaining("expected=1501.2")             // 期望值
                .hasMessageContaining("actual=1501.35")              // 实际值
                .hasMessageContaining("delta=");                     // 偏差
    }

    @Test
    void nullNanAndMissingAreEquivalentOnBothSides() {
        // expected NaN ≡ actual null；expected null ≡ actual NaN
        GoldenTable expected = base()
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"),
                        Double.NaN, null, 0L)
                .build();
        GoldenTable actual = base()
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"),
                        null, Double.NaN, 0L)
                .build();
        assertThatCode(() -> GoldenCompare.assertMatches(expected, actual))
                .doesNotThrowAnyException();
    }

    @Test
    void nullVersusValueIsAMismatch() {
        GoldenTable expected = base()
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"),
                        null, null, 0L)
                .build();
        GoldenTable actual = base()
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"),
                        5.0, null, 0L)
                .build();
        assertThatThrownBy(() -> GoldenCompare.assertMatches(expected, actual))
                .hasMessageContaining("close")
                .hasMessageContaining("expected=null")
                .hasMessageContaining("actual=5.0");
    }

    @Test
    void missingAndExtraRowKeysAreReported() {
        GoldenTable expected = base()
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"), 1.0, 1.0, 0L)
                .row(key("B.SZ", "2026-01-05"), "B.SZ", LocalDate.parse("2026-01-05"), 2.0, 1.0, 0L)
                .build();
        GoldenTable actual = base()
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"), 1.0, 1.0, 0L)
                .row(key("C.SZ", "2026-01-06"), "C.SZ", LocalDate.parse("2026-01-06"), 3.0, 1.0, 0L)
                .build();
        assertThatThrownBy(() -> GoldenCompare.assertMatches(expected, actual))
                .hasMessageContaining("B.SZ")      // expected 有、actual 缺
                .hasMessageContaining("C.SZ");     // actual 多余
    }

    @Test
    void columnMissingFromActualIsReported() {
        GoldenTable.Builder b = base()
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"), 1.0, 1.0, 0L);
        GoldenTable actual = GoldenTable.builder("symbol", "date", "close")
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"), 1.0)
                .build();
        assertThatThrownBy(() -> GoldenCompare.assertMatches(b.build(), actual))
                .hasMessageContaining("turnover_rate")
                .hasMessageContaining("streak");
    }

    @Test
    void extraActualColumnsAreIgnoredAndToleranceIsConfigurable() {
        System.setProperty("testfix.golden.tolerance", "1e-3");
        GoldenTable expected = base()
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"), 1000.0, 1.0, 0L)
                .build();
        // actual 含全部期望列 + 一个 Java 侧中间列（extra_col 不参与比对）
        GoldenTable actual = GoldenTable.builder("symbol", "date", "close", "turnover_rate",
                        "streak", "extra_col")
                .row(key("A.SZ", "2026-01-05"), "A.SZ", LocalDate.parse("2026-01-05"),
                        1000.1, 1.0, 0L, "ignored")
                .build();
        // 宽容差下 1e-4 相对偏差通过
        assertThatCode(() -> GoldenCompare.assertMatches(expected, actual))
                .doesNotThrowAnyException();
    }
}
