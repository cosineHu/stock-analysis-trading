package com.cosine.stock.infrastructure.storage.market;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M133：instruments 维表的 <b>round-trip 不变量</b>（写入不得丢列）。
 *
 * <p>缺陷背景：{@code upsert()} 曾把 {@code region / float_shares / tick_size /
 * limit_up / limit_down / as_of} 一律写死 {@code null}（M132 修 {@code total_shares}
 * 时发现同族）。上游 instruments 这七列**全部 5558/5558 有值**，于是「读进来 →
 * 写回去」会静默丢掉整行的一半字段。这类缺陷在编译、tsc、任何只读测试里都不可见
 * ——只有「写完再读、逐字段比对」能抓。
 *
 * <p>本测试是该不变量的机器可读形态：全字段构造 → upsert → all() 读回 → 逐列相等。
 * 任何一列被写死成 null，本测试立刻红。
 */
class ParquetInstrumentsRoundTripTest {

    @TempDir
    Path dir;

    @Test
    void everyColumnSurvivesWriteAndReadBack() {
        ParquetInstrumentsRepository repo = new ParquetInstrumentsRepository(dir.toString());
        ParquetInstrumentsRepository.InstrumentRow original =
                new ParquetInstrumentsRepository.InstrumentRow(
                        "600519.SH", "贵州茅台", "600519", "SH", "stock",
                        "2001-08-27",                       // listingDate
                        1_256_197_800.0,                    // totalShares
                        "CN",                               // region
                        1_256_197_800.0,                    // floatShares
                        0.01,                               // tickSize
                        1850.00,                            // limitUp
                        1514.00,                            // limitDown
                        "2026-09-07");                      // asOf

        repo.upsert(List.of(original));

        var readBack = repo.all().get("600519.SH");
        assertThat(readBack).as("round-trip 后必须仍能读到该 symbol").isNotNull();
        assertThat(readBack).isEqualTo(original);
    }

    @Test
    void nullsStayNullAndDoNotBecomeZero() {
        // 缺料保持 null（ADR-0003：不补零）——只给五参，其余七列应原样为 null
        ParquetInstrumentsRepository repo = new ParquetInstrumentsRepository(dir.toString());
        var minimal = new ParquetInstrumentsRepository.InstrumentRow(
                "000001.SZ", "平安银行", "000001", "SZ", "stock");

        repo.upsert(List.of(minimal));

        var readBack = repo.all().get("000001.SZ");
        assertThat(readBack).isNotNull();
        assertThat(readBack.name()).isEqualTo("平安银行");
        assertThat(readBack.listingDate()).isNull();
        assertThat(readBack.totalShares()).isNull();
        assertThat(readBack.floatShares()).isNull();
        assertThat(readBack.asOf()).isNull();
    }

    @Test
    void asOfDateRoundTripsThroughEpochDay() {
        // date32 列经 epochDay 往返：格式差异（Integer vs LocalDate）不得让整列读成 null
        ParquetInstrumentsRepository repo = new ParquetInstrumentsRepository(dir.toString());
        repo.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "600000.SH", "浦发银行", "600000", "SH", "stock",
                "1999-11-10", 2_933_800_000.0, "CN", 2_933_800_000.0,
                0.01, 12.34, 10.10, "2026-11-20")));

        var readBack = repo.all().get("600000.SH");
        assertThat(readBack.asOf()).isEqualTo("2026-11-20");
        assertThat(readBack.listingDate()).isEqualTo("1999-11-10");
        assertThat(readBack.limitUp()).isEqualTo(12.34);
        assertThat(readBack.limitDown()).isEqualTo(10.10);
    }
}
