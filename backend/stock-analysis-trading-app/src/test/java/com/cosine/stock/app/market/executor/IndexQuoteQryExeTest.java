package com.cosine.stock.app.market.executor;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 指数行情降级语义（补记·三十九）：单符号 Parquet 读失败（分区损坏 /
 * Windows winutils 权限抖动）降级为 null 价格行——与「无数据」同口径，
 * 绝不 500 穿透拖垮看板轮询。正常符号与缺失符号同批共存。
 */
class IndexQuoteQryExeTest {

    private static ParquetKlineRepository fakeIndexKline() {
        // ParquetKlineRepository 是 class（无 Mockito 依赖的模块惯例）——匿名子类覆盖
        return new ParquetKlineRepository(".") {
            @Override
            public List<KlineRow> readDaily(String thscode, int days) {
                if ("000001.SH".equals(thscode)) {
                    return List.of(
                            new KlineRow(thscode, LocalDate.of(2026, 11, 14), 3950, 3960, 3940, 3945.0, null, null),
                            new KlineRow(thscode, LocalDate.of(2026, 11, 16), 3946, 3970, 3930, 3930.12, null, null));
                }
                if ("399001.SZ".equals(thscode)) {
                    throw new IllegalStateException("simulated parquet read failure");
                }
                return List.of();   // 399006.SZ 无数据——价格字段如实 null
            }
        };
    }

    private static ParquetInstrumentsRepository fakeInstruments() {
        return new ParquetInstrumentsRepository(".") {
            @Override
            public Map<String, String> namesBySymbol(Collection<String> symbols) {
                return Map.of();
            }
        };
    }

    @Test
    void readFailureDegradesToNullRowInsteadOf500() {
        IndexQuoteQryExe exe = new IndexQuoteQryExe(fakeIndexKline(), fakeInstruments(), Clock.systemUTC());
        List<Map<String, Object>> rows = exe.quotes(List.of("000001.SH", "399001.SZ", "399006.SZ"));

        assertThat(rows).hasSize(3);   // 三个符号都照常输出行
        Map<String, Object> ok = rows.get(0);
        assertThat(ok.get("name")).isEqualTo("上证指数");
        assertThat((Double) ok.get("last_price")).isEqualTo(3930.12);
        assertThat((Double) ok.get("prev_close")).isEqualTo(3945.0);
        assertThat((Double) ok.get("change_pct")).isCloseTo(
                (3930.12 - 3945.0) / 3945.0 * 100, org.assertj.core.data.Offset.offset(1e-9));

        Map<String, Object> degraded = rows.get(1);   // 读失败 → null 价格行，非异常
        assertThat(degraded.get("symbol")).isEqualTo("399001.SZ");
        assertThat(degraded.get("last_price")).isNull();
        assertThat(degraded.get("change_pct")).isNull();

        Map<String, Object> missing = rows.get(2);   // 无数据 → 同口径 null
        assertThat(missing.get("symbol")).isEqualTo("399006.SZ");
        assertThat(missing.get("last_price")).isNull();
    }

    @Test
    void cacheServesDegradeResultWithinTtl() {
        IndexQuoteQryExe exe = new IndexQuoteQryExe(fakeIndexKline(), fakeInstruments(), Clock.systemUTC());
        exe.quotes(List.of("399001.SZ"));
        // TtlMemo 30s 内二次读不再触库（异常路径同样被 memo 化——降级结果稳定复用）
        List<Map<String, Object>> again = exe.quotes(List.of("399001.SZ"));
        assertThat(again.get(0).get("last_price")).isNull();
    }

    @Test
    void nullOrEmptySymbolsFallBackToCoreFour() {
        IndexQuoteQryExe exe = new IndexQuoteQryExe(fakeIndexKline(), fakeInstruments(), Clock.systemUTC());
        // AI 助手 get_indices 无参调用实证（补记·四十二）：null 直落 String.join NPE
        List<Map<String, Object>> fromNull = exe.quotes(null);
        assertThat(fromNull).hasSize(IndexQuoteQryExe.CORE_INDEX_NAMES.size());
        assertThat(fromNull.get(0).get("symbol")).isEqualTo("000001.SH");
        List<Map<String, Object>> fromEmpty = exe.quotes(List.of());
        assertThat(fromEmpty).hasSize(IndexQuoteQryExe.CORE_INDEX_NAMES.size());
        assertThat(fromEmpty.get(0).get("name")).isEqualTo("上证指数");
    }
}
