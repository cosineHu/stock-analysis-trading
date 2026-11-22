package com.cosine.stock.app.ai.analyze;

import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient.MinuteBar;
import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient.MinuteSeries;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

/**
 * 午盘指数统计纯函数（M76 {@link AiAnalyzeExe#middayStatsOf}）。
 *
 * <p>回归意义：午盘简报的指数段由分钟会话现算，东财 klt=1 与腾讯分时两种
 * 源的字段完备度不同——腾讯分时仅 close（不造 OHLC/额），这里把「缺=如实
 * null、不补零」（ADR-0003）锁死，防止后续把腾讯兜底源的字段造满。
 */
final class MiddayStatsTest {

    private static MinuteBar bar(String dt, Double open, Double close, Double high,
                                 Double low, Double amount) {
        return new MinuteBar(dt, open, close, high, low, null, amount);
    }

    @Test
    void eastmoneyFullBarsComputeOhlcAmountAndChange() {
        MinuteSeries s = new MinuteSeries("2026-11-22", 3400.0, List.of(
                bar("2026-11-22 09:31", 3401.0, 3402.0, 3403.0, 3400.5, 1.2e8),
                bar("2026-11-22 09:32", 3402.0, 3405.0, 3406.0, 3401.0, 2.0e8),
                bar("2026-11-22 09:33", 3405.0, 3410.0, 3412.0, 3404.0, 0.8e8)));
        AiAnalyzeExe.MiddayIndexStats st = AiAnalyzeExe.middayStatsOf("上证指数", s);
        assertThat(st).isNotNull();
        assertThat(st.name()).isEqualTo("上证指数");
        assertThat(st.last()).isEqualTo(3410.0);
        assertThat(st.preClose()).isEqualTo(3400.0);
        assertThat(st.changePct()).isCloseTo(0.294, offset(0.001));
        assertThat(st.open()).isEqualTo(3401.0);
        assertThat(st.high()).isEqualTo(3412.0);
        assertThat(st.low()).isEqualTo(3400.5);
        assertThat(st.amount()).isCloseTo(4.0e8, offset(1.0));
        assertThat(st.asOfTime()).isEqualTo("2026-11-22 09:33");
    }

    @Test
    void tencentCloseOnlyLeavesOhlcAmountNull() {
        MinuteSeries s = new MinuteSeries("2026-11-22", 3400.0, List.of(
                bar("2026-11-22 09:31", null, 3402.0, null, null, null),
                bar("2026-11-22 09:32", null, 3405.0, null, null, null)));
        AiAnalyzeExe.MiddayIndexStats st = AiAnalyzeExe.middayStatsOf("上证指数", s);
        assertThat(st).isNotNull();
        assertThat(st.last()).isEqualTo(3405.0);
        assertThat(st.changePct()).isCloseTo(0.147, offset(0.001));
        assertThat(st.open()).isNull();
        assertThat(st.high()).isNull();
        assertThat(st.low()).isNull();
        assertThat(st.amount()).as("腾讯源无逐根额,不得造数").isNull();
        assertThat(st.asOfTime()).isEqualTo("2026-11-22 09:32");
    }

    @Test
    void nullPreCloseYieldsNullChangePct() {
        MinuteSeries s = new MinuteSeries("2026-11-22", null, List.of(
                bar("2026-11-22 09:31", 3401.0, 3402.0, 3403.0, 3400.5, 1.2e8)));
        AiAnalyzeExe.MiddayIndexStats st = AiAnalyzeExe.middayStatsOf("上证指数", s);
        assertThat(st).isNotNull();
        assertThat(st.changePct()).as("昨收缺失不得造涨跌幅").isNull();
        assertThat(st.last()).isEqualTo(3402.0);
    }

    @Test
    void emptyBarsAndNullTailCloseYieldNull() {
        assertThat(AiAnalyzeExe.middayStatsOf("上证指数",
                new MinuteSeries("2026-11-22", 3400.0, List.of()))).isNull();
        assertThat(AiAnalyzeExe.middayStatsOf("上证指数",
                new MinuteSeries("2026-11-22", 3400.0,
                        List.of(bar("2026-11-22 09:31", null, null, null, null, null)))))
                .as("末根无收盘价→会话无可用行情").isNull();
    }
}
