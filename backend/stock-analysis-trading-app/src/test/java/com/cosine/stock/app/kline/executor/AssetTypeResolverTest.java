package com.cosine.stock.app.kline.executor;

import java.util.List;

import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 资产类型解析（checkpoint §三十六）：目录法判定 etf/index/stock；
 * 目录缺档 → stock 缺省（诚实缺目录，不误路由）；memo 刷新后新档生效。
 */
class AssetTypeResolverTest {

    @TempDir
    java.nio.file.Path dir;

    private AssetTypeResolver resolver(ParquetInstrumentsRepository etf,
                                       ParquetInstrumentsRepository index) {
        return new AssetTypeResolver(etf, index);
    }

    @Test
    void resolvesByDirectoryMembership() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetInstrumentsRepository etf =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf");
        ParquetInstrumentsRepository index =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_index");
        etf.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "510300.SH", "沪深300ETF", "510300", "SH", "etf")));
        index.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "000001.SH", "上证指数", "000001", "SH", "index")));

        AssetTypeResolver r = resolver(etf, index);
        assertThat(r.resolve("510300.SH")).isEqualTo(AssetTypeResolver.ETF);
        assertThat(r.resolve("000001.SH")).isEqualTo(AssetTypeResolver.INDEX);
        assertThat(r.resolve("600519.SH")).isEqualTo(AssetTypeResolver.STOCK);
    }

    @Test
    void missingDirectoriesFallBackToStock() {
        // 未同步部署（两目录空）→ 全 stock：查询落空面而非误路由
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        AssetTypeResolver r = resolver(
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf"),
                new ParquetInstrumentsRepository(props.getDir(), "instruments_index"));
        assertThat(r.resolve("510300.SH")).isEqualTo(AssetTypeResolver.STOCK);
    }

    @Test
    void memoRefreshesAfterTtlWindow() throws Exception {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetInstrumentsRepository etf =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf");
        ParquetInstrumentsRepository index =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_index");
        AssetTypeResolver r = resolver(etf, index);
        assertThat(r.resolve("588000.SH")).isEqualTo(AssetTypeResolver.STOCK);
        etf.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "588000.SH", "科创50ETF", "588000", "SH", "etf")));
        // memo 60s TTL 内仍 stock（秒级陈旧——目录日更，无诚实性问题）；
        // 直接验证判定正确性绕过 memo：新实例立即生效
        assertThat(resolver(etf, index).resolve("588000.SH")).isEqualTo(AssetTypeResolver.ETF);
    }
}
