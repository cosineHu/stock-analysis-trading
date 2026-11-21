package com.cosine.stock.app.kline.executor;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.indicator.LimitStreakCalculator;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * enriched 日K更新（票 M2-04）：盘后管道 kline-sync / adjustment-sync 之后
 * 对同步标的重算 15 列 enriched 行并落盘（{@link ParquetEnrichedRepository}）。
 *
 * <p>口径 = TSP compute_enriched 存储段镜像：全量原始日K → {@link HaltDayFilter}
 * 剔停牌（TSP filter_halt_days）→ {@link ForwardAdjustmentCalculator} 前复权
 * （adj_factor 仓储，票14）→ {@link LimitStreakCalculator} 连板/连跌 →
 * {@link EnrichedRow}（turnover_rate/quote_ts 本票未接线保持 null）。
 *
 * <p><b>全历史重算</b>：连板计数是自标的全历史推进的递推状态，窗口局部重算会
 * 丢继承段（golden 票01 注），故每标的自首行起重算后按 (symbol,date) upsert——
 * 同键覆盖、无修订信息场景下天然幂等（重跑安全，管道 job 幂等键沿用票15）。
 *
 * <p><b>ST / 无涨跌幅窗口口径</b>（TSP 批管道 instruments join 镜像）：
 * riskWarning 取 instruments.name 的 ST 标记（{@link PriceLimits#isRiskWarningName}），
 * listing_date 传 {@link LimitStreakCalculator#streaks} 做注册制新股窗口判定；
 * 维表缺行/缺列时按上游 null listing_date 语义退化为不判定。
 */
@Component
public class EnrichedUpdateExe {

    private final ParquetKlineRepository klineRepository;
    private final ParquetAdjFactorRepository adjFactorRepository;
    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetInstrumentsRepository instrumentsRepository;

    public EnrichedUpdateExe(ParquetKlineRepository klineRepository,
                             ParquetAdjFactorRepository adjFactorRepository,
                             ParquetEnrichedRepository enrichedRepository,
                             ParquetInstrumentsRepository instrumentsRepository) {
        this.klineRepository = klineRepository;
        this.adjFactorRepository = adjFactorRepository;
        this.enrichedRepository = enrichedRepository;
        this.instrumentsRepository = instrumentsRepository;
    }

    /**
     * 重算并落盘指定标的（symbol 可为裸代码，内部归一 thscode）；返回落盘行数合计。
     *
     * <p>读路径为批量式（issue enriched-scan-perf/01）：kline 全分区一次读入按
     * symbol 分组、adj_factor 单文件一次读入按 symbol 分组——替代逐标的
     * readDaily/read 的 O(标的×分区) 次文件打开（5558 只实测 2.5h+，批量后
     * 降为分区数次）；计算与落盘语义不变（同标的全历史递推 + (symbol,date) upsert）。
     */
    public int sync(List<String> symbols) {
        Set<String> thsCodes = new HashSet<>();
        for (String symbol : symbols) {
            thsCodes.add(Thscode.normalize(symbol));
        }
        Map<String, List<KlineRow>> klineBySymbol =
                klineRepository.readAllGroupedBySymbol(thsCodes);
        Map<String, List<AdjustmentFactor>> factorsBySymbol =
                adjFactorRepository.readAllGroupedBySymbol();
        Map<String, ParquetInstrumentsRepository.InstrumentRow> instruments =
                instrumentsRepository.all();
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
            ParquetInstrumentsRepository.InstrumentRow instrument = instruments.get(thscode);
            boolean riskWarning = instrument != null
                    && PriceLimits.isRiskWarningName(instrument.name());
            LocalDate listingDate = parseListingDate(
                    instrument == null ? null : instrument.listingDate());
            List<LimitStreak> streaks =
                    LimitStreakCalculator.streaks(raw, factors, riskWarning, listingDate);
            for (int i = 0; i < raw.size(); i++) {
                rows.add(EnrichedRow.builder(raw.get(i), adjusted.get(i))
                        .streaks(streaks.get(i))
                        .build());
            }
        }
        return rows.isEmpty() ? 0 : enrichedRepository.upsert(rows);
    }

    /** instruments listing_date 列值 → date（ISO 前 10 位；上游 parse_listing_date 同容错）。
     *  M53/M54：共享（KlineDailyQryExe 读侧 + WatchlistEnrichedQryExe 自选行 walk 同口径解析）。 */
    public static LocalDate parseListingDate(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(value.substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
