package com.cosine.stock.app.ai.expert;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M5-02 ④输入包面：组装器纯函数断言（数据段进 prompt、缺失占位不补零）。
 * 零 gateway 依赖、零 LLM——纯字符串进出（DSA 组装语义移植面，来源见
 * {@code ExpertInputPack} 类注释）。
 */
class ExpertInputPackTest {

    private static final ExpertInputPack.QuoteSnapshot QUOTE = new ExpertInputPack.QuoteSnapshot(
            1690.0, 1712.5, 1685.0, 1700.5, 1.25, 0.87);

    private static final List<ExpertInputPack.DailyBar> FIVE_BARS = List.of(
            new ExpertInputPack.DailyBar("2026-09-04", 1680.0, -0.4, 0.9),
            new ExpertInputPack.DailyBar("2026-09-07", 1685.5, 0.33, 1.1),
            new ExpertInputPack.DailyBar("2026-09-08", 1679.2, -0.37, 0.8),
            new ExpertInputPack.DailyBar("2026-09-09", 1690.0, 0.64, 1.0),
            new ExpertInputPack.DailyBar("2026-09-10", 1700.5, 0.62, 0.87));

    @Test
    void technicalSegmentCarriesQuoteAndFiveBarLines() {
        String segment = ExpertInputPack.technical("600519", "贵州茅台", "2026-09-10", QUOTE, FIVE_BARS);

        // 任务头与标的（DSA context pack 标的行语义）
        assertThat(segment).contains("600519").contains("贵州茅台").contains("2026-09-10");
        // 行情快照（_macros.j2 字段口径）进段
        assertThat(segment).contains("1700.5").contains("+1.25%").contains("+0.87%");
        // 近 5 个交易日摘要行逐日进段
        for (String date : new String[]{"2026-09-04", "2026-09-07", "2026-09-08", "2026-09-09", "2026-09-10"}) {
            assertThat(segment).contains(date);
        }
        // DSA 数据限制规则节
        assertThat(segment).contains("## 数据限制").contains("不补零").contains("dataCoverage");
    }

    @Test
    void missingValuesArePlaceholderNeverZeroFilled() {
        ExpertInputPack.QuoteSnapshot gappy = new ExpertInputPack.QuoteSnapshot(
                null, Double.NaN, 1685.0, null, Double.NEGATIVE_INFINITY, 0.87);
        List<ExpertInputPack.DailyBar> gappyBars = List.of(
                new ExpertInputPack.DailyBar("2026-09-10", null, Double.NaN, null));

        String segment = ExpertInputPack.technical("600519", "贵州茅台", "2026-09-10", gappy, gappyBars);

        // null/NaN/Infinity → 「（缺失）」占位
        assertThat(segment).contains(ExpertInputPack.MISSING);
        // 不补零：占位而非 0/null/NaN 回显
        assertThat(segment).doesNotContain("null").doesNotContain("NaN").doesNotContain("0.0");
        // 完整缺失面：快照与近 5 日均为占位行
        assertThat(segment).contains("### 行情快照（当日）").contains("### 近 5 个交易日（enriched 摘要行）");
    }

    @Test
    void nullQuoteAndEmptyBarsRenderMissingSection() {
        String segment = ExpertInputPack.technical("600519", null, "2026-09-10", null, List.of());
        assertThat(segment).contains("### 行情快照（当日）").contains(ExpertInputPack.MISSING);
        assertThat(segment).contains("### 近 5 个交易日（enriched 摘要行）").contains(ExpertInputPack.MISSING);
        // null 股票名不出现占位括号（仅省略）
        assertThat(segment).doesNotContain("（null）");
    }

    @Test
    void intelSegmentPassesFuyaoTextThroughVerbatim() {
        String fuyao = "fuyao 情报原文：三季报超预期；某券商上调评级至买入；传闻扩建产能（未经证实）";
        String segment = ExpertInputPack.intel("600519", "贵州茅台", "2026-09-10", fuyao);
        assertThat(segment).contains(fuyao);                       // 透传不加工
        assertThat(segment).contains("情报包文本（透传）");
        assertThat(segment).contains("## 数据限制");

        String blank = ExpertInputPack.intel("600519", "贵州茅台", "2026-09-10", "  ");
        assertThat(blank).contains(ExpertInputPack.MISSING);       // 空情报如实占位
    }

    @Test
    void riskSegmentCarriesAnomalyTriggerLines() {
        String segment = ExpertInputPack.risk("600519", "贵州茅台", "2026-09-10",
                List.of("放量异动：成交量 2.3 倍于 20 日均量", "振幅异动：日内振幅 6.2%"));
        assertThat(segment).contains("当日异动触发清单")
                .contains("放量异动：成交量 2.3 倍于 20 日均量")
                .contains("振幅异动：日内振幅 6.2%");

        String empty = ExpertInputPack.risk("600519", "贵州茅台", "2026-09-10", List.of());
        assertThat(empty).contains("（当日无触发记录）").contains(ExpertInputPack.MISSING);
        assertThat(empty).doesNotContain("放量异动");
    }

    @Test
    void specialistSegmentCarriesStrategySignalLines() {
        // 留接口面：本轮直接接受 List<String>，票 03/04 数据面接通后签名不变
        String segment = ExpertInputPack.specialist("600519", "贵州茅台", "2026-09-10",
                List.of("ladder_official 触发：梯量阶梯满足", "hot_rank_up 触发：热度排名跃升"));
        assertThat(segment).contains("当日 builtin 策略触发信号清单")
                .contains("ladder_official 触发：梯量阶梯满足")
                .contains("hot_rank_up 触发：热度排名跃升");

        String empty = ExpertInputPack.specialist("600519", "贵州茅台", "2026-09-10", null);
        assertThat(empty).contains("（当日无策略触发信号）").contains(ExpertInputPack.MISSING);
    }
}
