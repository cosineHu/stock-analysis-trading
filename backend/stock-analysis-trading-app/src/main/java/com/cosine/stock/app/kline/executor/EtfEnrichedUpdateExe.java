package com.cosine.stock.app.kline.executor;

import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * ETF enriched 日K更新（checkpoint §三十五；上游 index_sync._persist_etf_frame
 * → {@code compute_enriched(hist, factors=…, instruments=None)} 对偶）：
 * kline_etf_daily 全历史 → {@link HaltDayFilter}（上游 filter_halt_days 无条件）
 * → {@link ForwardAdjustmentCalculator} 前复权（adj_factor_etf）→
 * {@link EnrichedRow} 落盘 kline_etf_enriched 分区。
 *
 * <p><b>无连板/ST 面（上游 instruments=None 同语义）</b>：ETF 不套 A股涨跌停/
 * 连板逻辑，streaks 恒 (0,0)（{@link EnrichedRow} builder 缺省）；同理无
 * riskWarning/listing_date 判定。
 *
 * <p><b>全历史重算</b>（同 {@link EnrichedUpdateExe} 个股面）：前复权
 * ratio=cum/total，新除权事件改写全部历史价——窗口局部重算会留未复权跳空
 * （上游 _persist_etf_frame 注释同口径），故每标的自首行起重算后按
 * (symbol,date) upsert，重跑幂等。
 */
@Component
public class EtfEnrichedUpdateExe {

    private final ParquetKlineRepository etfKline;
    private final ParquetAdjFactorRepository etfFactors;
    private final ParquetEnrichedRepository etfEnriched;

    public EtfEnrichedUpdateExe(
            @Qualifier("parquetEtfKlineRepository") ParquetKlineRepository etfKline,
            @Qualifier("parquetEtfAdjFactorRepository") ParquetAdjFactorRepository etfFactors,
            @Qualifier("parquetEtfEnrichedRepository") ParquetEnrichedRepository etfEnriched) {
        this.etfKline = etfKline;
        this.etfFactors = etfFactors;
        this.etfEnriched = etfEnriched;
    }

    /** 重算并落盘指定标的（symbol 可为裸代码，内部归一 thscode）；返回落盘行数合计。 */
    public int sync(List<String> symbols) {
        Set<String> thsCodes = new HashSet<>();
        for (String symbol : symbols) {
            thsCodes.add(Thscode.normalize(symbol));
        }
        Map<String, List<KlineRow>> klineBySymbol = etfKline.readAllGroupedBySymbol(thsCodes);
        Map<String, List<AdjustmentFactor>> factorsBySymbol = etfFactors.readAllGroupedBySymbol();
        List<EnrichedRow> rows = new ArrayList<>();
        for (String symbol : symbols) {
            String thscode = Thscode.normalize(symbol);
            List<KlineRow> raw =
                    HaltDayFilter.filter(klineBySymbol.getOrDefault(thscode, List.of()));
            if (raw.isEmpty()) {
                continue;   // 无本地行情（未同步/未知标的）：跳过，不造数
            }
            List<AdjustmentFactor> factors =
                    factorsBySymbol.getOrDefault(thscode, List.of());
            List<KlineRow> adjusted = ForwardAdjustmentCalculator.forwardAdjust(raw, factors);
            for (int i = 0; i < raw.size(); i++) {
                // streaks 缺省 (0,0)：ETF 无 A股涨跌停/连板面（上游 instruments=None）
                rows.add(EnrichedRow.builder(raw.get(i), adjusted.get(i)).build());
            }
        }
        return rows.isEmpty() ? 0 : etfEnriched.upsert(rows);
    }
}
