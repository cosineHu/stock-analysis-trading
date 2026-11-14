package com.cosine.stock.app.etf;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ETF 看板执行器（§四十一）：目录 × 最新 enriched 分区 left-join + 次新分区
 * 涨跌幅；目录有而行情缺 → 行情列 null；行情有而目录缺 → name=null 追加；
 * 冷启动 → as_of=null + rows 空。零外呼纯本地投影。
 */
class EtfBoardQryExeTest {

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate D1 = LocalDate.of(2026, 7, 6);
    static final LocalDate D2 = LocalDate.of(2026, 7, 7);

    private EtfBoardQryExe rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new EtfBoardQryExe(
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched"),
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf"));
    }

    private static void seed(ParquetEnrichedRepository repo, String symbol,
                             LocalDate date, double close) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7);
        repo.upsert(List.of(EnrichedRow.builder(raw, raw).build()));
    }

    @Test
    void boardJoinsDirectoryWithLatestPartitionAndComputesChangePct() {
        ParquetEnrichedRepository enriched =
                new ParquetEnrichedRepository(dir.toAbsolutePath().toString(), "kline_etf_enriched");
        ParquetInstrumentsRepository instruments =
                new ParquetInstrumentsRepository(dir.toAbsolutePath().toString(), "instruments_etf");
        seed(enriched, "510300.SH", D1, 4.0);
        seed(enriched, "510300.SH", D2, 4.1);   // +2.5%
        seed(enriched, "999999.SH", D2, 10.0);  // 行情有而目录缺 → name=null 追加
        instruments.upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "510300.SH", "沪深300ETF", "510300", "SH", "etf"),
                new ParquetInstrumentsRepository.InstrumentRow(
                        "510500.SH", "中证500ETF", "510500", "SH", "etf")));  // 无行情 → null

        Map<String, Object> body = rig().board();
        assertThat(body.get("as_of")).isEqualTo(D2.toString());
        assertThat(body.get("total")).isEqualTo(3L);

        @SuppressWarnings("unchecked")
        List<EtfBoardQryExe.BoardRow> rows = (List<EtfBoardQryExe.BoardRow>) body.get("rows");
        assertThat(rows).hasSize(3);
        // symbol 稳定序
        assertThat(rows.get(0).symbol()).isEqualTo("510300.SH");
        assertThat(rows.get(0).name()).isEqualTo("沪深300ETF");
        assertThat(rows.get(0).close()).isEqualTo(4.1);
        assertThat(rows.get(0).changePct()).isCloseTo(2.5, within(1.0e-9));
        assertThat(rows.get(0).volume()).isEqualTo(1_000_000.0);
        // 目录有而行情缺：行情列如实 null
        assertThat(rows.get(1).symbol()).isEqualTo("510500.SH");
        assertThat(rows.get(1).close()).isNull();
        assertThat(rows.get(1).changePct()).isNull();
        // 行情有而目录缺：诚实缺名
        assertThat(rows.get(2).symbol()).isEqualTo("999999.SH");
        assertThat(rows.get(2).name()).isNull();
        assertThat(rows.get(2).close()).isEqualTo(10.0);
        assertThat(rows.get(2).changePct()).isNull();   // 无次新分区 → 不算涨跌
    }

    @Test
    void boardDegradesGracefullyWhenEmpty() {
        Map<String, Object> body = rig().board();
        assertThat(body.get("as_of")).isNull();
        assertThat(body.get("total")).isEqualTo(0L);
        assertThat((List<?>) body.get("rows")).isEmpty();
    }

    @Test
    void boardServesDirectoryNamesWithoutEnrichedData() {
        ParquetInstrumentsRepository instruments =
                new ParquetInstrumentsRepository(dir.toAbsolutePath().toString(), "instruments_etf");
        instruments.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "510300.SH", "沪深300ETF", "510300", "SH", "etf")));
        Map<String, Object> body = rig().board();
        assertThat(body.get("as_of")).isNull();
        assertThat(body.get("total")).isEqualTo(1L);
        @SuppressWarnings("unchecked")
        List<EtfBoardQryExe.BoardRow> rows = (List<EtfBoardQryExe.BoardRow>) body.get("rows");
        assertThat(rows.get(0).name()).isEqualTo("沪深300ETF");
        assertThat(rows.get(0).close()).isNull();
    }

    private static org.assertj.core.data.Offset<Double> within(double d) {
        return org.assertj.core.data.Offset.offset(d);
    }
}
