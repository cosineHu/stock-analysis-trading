package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.hadoop.ParquetReader;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * fuyao 全市场 dump Parquet → KlineRow 流式读取（票13）。
 * dump schema（endpoints-market-dumps.md 日K）：
 * thscode, currency, interval='1d', adjusted='none', date_ms(毫秒,Asia/Shanghai 零点),
 * open_price/high_price/low_price/close_price, volume(股), turnover(成交额)。
 * date_ms 按北京墙钟折算交易日；volume/turnover 缺失/null → null 保留，禁止补零。
 * 全量 dump ~945 万行 → 逐条流式回调（{@link #forEach}），由调用方分批入库。
 */
public class MarketDumpParquetReader {

    private static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    /** 流式逐条读取（内存占用与文件大小无关）。 */
    public void forEach(Path parquetFile, Consumer<KlineRow> consumer) {
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                new LocalInputFile(parquetFile)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                KlineRow row = toRow(rec);
                if (row != null) {
                    consumer.accept(row);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("dump parquet read failed: " + parquetFile, e);
        }
    }

    /** 小文件/测试便利方法。 */
    public List<KlineRow> readAll(Path parquetFile) {
        List<KlineRow> rows = new ArrayList<>();
        forEach(parquetFile, rows::add);
        return rows;
    }

    private static KlineRow toRow(GenericRecord rec) {
        Object thscode = rec.get("thscode");
        Object dateMs = rec.get("date_ms");
        if (thscode == null || !(dateMs instanceof Number ms)) {
            return null;
        }
        LocalDate date = Instant.ofEpochMilli(ms.longValue()).atZone(TRADE_ZONE).toLocalDate();
        return new KlineRow(
                Thscode.normalize(String.valueOf(thscode)),
                date,
                dbl(rec.get("open_price")),
                dbl(rec.get("high_price")),
                dbl(rec.get("low_price")),
                dbl(rec.get("close_price")),
                dblOrNull(rec.get("volume")),
                dblOrNull(rec.get("turnover")));
    }

    /** 价格缺失即拒绝该行（ADR-0003：null 不补零——价格造零会污染下游指标）。 */
    private static double dbl(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        throw new IllegalStateException("dump 行价格缺失（open/high/low/close 不可为 null）");
    }

    private static Double dblOrNull(Object value) {
        return value instanceof Number n ? n.doubleValue() : null;
    }
}
