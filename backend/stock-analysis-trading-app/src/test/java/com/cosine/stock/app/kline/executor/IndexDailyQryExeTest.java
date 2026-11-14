package com.cosine.stock.app.kline.executor;

import java.time.LocalDate;
import java.util.List;

import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 指数日K查询（checkpoint §三十三）：kline_index_daily 直读 + 双族指标现算
 * （上游 get_index_daily「读取后即时计算」同法）+ index_info 目录投影；
 * 空表 → 空 rows 不造数。
 */
class IndexDailyQryExeTest {

    @TempDir
    java.nio.file.Path dir;

    private ParquetKlineRepository indexKline;
    private ParquetInstrumentsRepository indexInstruments;
    private IndexDailyQryExe exe;

    private void setUpRepo() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        indexKline = new ParquetKlineRepository(props.getDir(), "kline_index_daily");
        indexInstruments = new ParquetInstrumentsRepository(props.getDir(), "instruments_index");
        exe = new IndexDailyQryExe(indexKline, indexInstruments);
    }

    @Test
    void queryComputesIndicatorsOnReadAndProjectsIndexInfo() {
        setUpRepo();
        var start = LocalDate.of(2026, 1, 5);
        List<com.cosine.stock.domain.market.KlineRow> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) {
            var date = start.plusDays(i);
            rows.add(new com.cosine.stock.domain.market.KlineRow(
                    "000001.SH", date, 10.0 + i, 10.5 + i, 9.5 + i, 10.2 + i,
                    1_000_000.0, 1_000_000.0 * 10));
        }
        indexKline.upsert(rows);
        indexInstruments.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "000001.SH", "上证指数", "000001", "SH", "index")));

        var result = exe.query("000001.SH", 10);
        assertThat(result.symbol()).isEqualTo("000001.SH");
        assertThat(result.name()).isEqualTo("上证指数");
        assertThat(result.indexInfo()).isNotNull();
        assertThat(result.indexInfo().name()).isEqualTo("上证指数");
        // 窗口 10 行 + 指标全量现算（ma20 在窗口内可算——30 根预热充足）
        assertThat(result.rows()).hasSize(10);
        var last = result.rows().getLast();
        assertThat(last.kline().date()).isEqualTo(start.plusDays(29));
        // ma5 = 最近 5 根收盘均值（收盘 10.2+25..10.2+29 → 34.2+27）
        double closeBase = 10.2 + 25;
        assertThat(last.trend().ma5()).isCloseTo(
                (closeBase + closeBase + 1 + closeBase + 2 + closeBase + 3 + closeBase + 4) / 5,
                within(1e-6));
        assertThat(last.oscillator()).isNotNull();
    }

    @Test
    void emptyTableYieldsEmptyRowsWithoutFabrication() {
        setUpRepo();
        var result = exe.query("399001.SZ", 30);
        assertThat(result.rows()).isEmpty();
        assertThat(result.indexInfo()).isNull();
        assertThat(result.name()).isEqualTo("399001.SZ");   // 目录缺档 → symbol 兜底
    }
}
