package com.cosine.stock.app.etf;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ETF 看板查询（§四十一，vendor 前端 custom/etf 扩展页数据底座——§三十五~四十
 * ETF 数据面到消费面的最后一跳）：{@code GET /api/etf/board} 执行器。
 *
 * <p>纯本地数据面投影（零外呼——看板是已同步数据的真实视图，不做实时补抓，
 * 单标的实时快照走既有 /api/fund/snapshot 场内档）：instruments_etf 目录
 * left-join kline_etf_enriched 最新分区（前复权收盘/量额），涨跌幅对
 * <b>次新分区</b>前复权收盘计算（复权口径下百分比经济意义正确；ETF 极少
 * 除权，两口径日常一致）。目录有而行情缺 → 行情列如实 null（不补零）；
 * 行情有而目录缺 → 追加 name=null 行（诚实缺名）；双空 → rows 空数组 +
 * as_of=null（冷启动优雅降级，不 500）。行序 symbol 稳定序，排序权在前端。
 */
@Component
public class EtfBoardQryExe {

    private final ParquetEnrichedRepository etfEnrichedRepository;
    private final ParquetInstrumentsRepository etfInstrumentsRepository;

    public EtfBoardQryExe(
            @Qualifier("parquetEtfEnrichedRepository")
            ParquetEnrichedRepository etfEnrichedRepository,
            @Qualifier("parquetEtfInstrumentsRepository")
            ParquetInstrumentsRepository etfInstrumentsRepository) {
        this.etfEnrichedRepository = etfEnrichedRepository;
        this.etfInstrumentsRepository = etfInstrumentsRepository;
    }

    /** GET /api/etf/board：{as_of, total, rows}（snake_case 契约，裸投影无 COLA 包装）。 */
    public Map<String, Object> board() {
        List<LocalDate> dates = etfEnrichedRepository.partitionDatesDesc();
        LocalDate asOf = dates.isEmpty() ? null : dates.get(0);
        Map<String, EnrichedRow> latest = dates.isEmpty()
                ? Map.of()
                : bySymbol(etfEnrichedRepository.readPartitionAll(dates.get(0)));
        Map<String, EnrichedRow> prev = dates.size() < 2
                ? Map.of()
                : bySymbol(etfEnrichedRepository.readPartitionAll(dates.get(1)));
        Map<String, ParquetInstrumentsRepository.InstrumentRow> directory =
                etfInstrumentsRepository.all();

        Map<String, BoardRow> rows = new HashMap<>();
        for (Map.Entry<String, ParquetInstrumentsRepository.InstrumentRow> e : directory.entrySet()) {
            rows.put(e.getKey(), buildRow(e.getKey(), e.getValue().name(),
                    latest.get(e.getKey()), prev.get(e.getKey())));
        }
        // 行情有而目录缺：诚实缺名追加（不静默丢弃已同步标的）
        for (String symbol : latest.keySet()) {
            if (!rows.containsKey(symbol)) {
                rows.put(symbol, buildRow(symbol, null, latest.get(symbol), prev.get(symbol)));
            }
        }

        List<BoardRow> ordered = new ArrayList<>(rows.values());
        ordered.sort(Comparator.comparing(BoardRow::symbol));
        Map<String, Object> body = new HashMap<>();
        body.put("as_of", asOf == null ? null : asOf.toString());
        body.put("total", (long) ordered.size());
        body.put("rows", ordered);
        return body;
    }

    private BoardRow buildRow(String symbol, String name, EnrichedRow latest, EnrichedRow prev) {
        Double changePct = null;
        if (latest != null && prev != null && prev.close() != 0.0) {
            changePct = (latest.close() - prev.close()) / prev.close() * 100.0;
        }
        return new BoardRow(symbol, name,
                latest == null ? null : latest.close(),
                changePct,
                latest == null ? null : latest.volume(),
                latest == null ? null : latest.amount());
    }

    /** 看板行投影（snake via @JsonProperty；null=未同步不补零）。 */
    public record BoardRow(
            String symbol,
            @JsonProperty("name") String name,
            @JsonProperty("close") Double close,
            @JsonProperty("change_pct") Double changePct,
            @JsonProperty("volume") Double volume,
            @JsonProperty("amount") Double amount) {
    }

    private static Map<String, EnrichedRow> bySymbol(List<EnrichedRow> rows) {
        Map<String, EnrichedRow> out = new HashMap<>();
        for (EnrichedRow row : rows) {
            out.put(row.symbol(), row);   // 分区 symbol 唯一不变量
        }
        return out;
    }
}
