package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.KlineRow;

import java.io.IOException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.io.LocalOutputFile;

/**
 * 票13 测试夹具：按 fuyao dump 契约 schema
 * （thscode,currency,interval,adjusted,date_ms,open/high/low/close_price,volume,turnover）
 * 写 Parquet fixture 文件。
 */
public final class DumpTestFixtures {

    public static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    static final Schema DUMP_SCHEMA = new Schema.Parser().parse("""
            {"type":"record","name":"market_dump_daily_k","fields":[
              {"name":"thscode","type":"string"},
              {"name":"currency","type":"string"},
              {"name":"interval","type":"string"},
              {"name":"adjusted","type":"string"},
              {"name":"date_ms","type":"long"},
              {"name":"open_price","type":"double"},
              {"name":"high_price","type":"double"},
              {"name":"low_price","type":"double"},
              {"name":"close_price","type":"double"},
              {"name":"volume","type":["null","double"],"default":null},
              {"name":"turnover","type":["null","double"],"default":null}
            ]}""");

    private DumpTestFixtures() {
    }

    public static void write(Path file, List<KlineRow> rows) throws IOException {
        try (var writer = AvroParquetWriter.<GenericRecord>builder(new LocalOutputFile(file))
                .withSchema(DUMP_SCHEMA)
                .config("parquet.avro.write-old-list-structure", "false")
                .build()) {
            for (KlineRow r : rows) {
                GenericRecord rec = new GenericData.Record(DUMP_SCHEMA);
                rec.put("thscode", r.symbol());
                rec.put("currency", "CNY");
                rec.put("interval", "1d");
                rec.put("adjusted", "none");
                rec.put("date_ms", r.date().atStartOfDay(TRADE_ZONE).toInstant().toEpochMilli());
                rec.put("open_price", r.open());
                rec.put("high_price", r.high());
                rec.put("low_price", r.low());
                rec.put("close_price", r.close());
                rec.put("volume", r.volume());
                rec.put("turnover", r.amount());
                writer.write(rec);
            }
        }
    }
}
