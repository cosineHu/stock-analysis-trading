package com.cosine.stock.app.kline.executor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicatorCalculator;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicatorCalculator;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 指数日K查询（checkpoint §三十三；上游 /api/index/daily 本地面同法——
 * 「从独立指数 parquet 读取后<b>即时计算</b>通用指标」，本仓个股查询面同款）：
 * kline_index_daily 直读（指数无复权/停牌面，raw 即已复权口径）→ 双族指标现算
 * → 输出窗口行（日期升序、含回看预热段之外的截取）。指标列由 web 层逐列展开
 * （null 保留，契约「NaN≡null」）。独立 kline_index_enriched 表不落（诚实偏差：
 * 上游磁盘窄表优化面，本仓读时现算同结果省一表）。
 */
@Component
public class IndexDailyQryExe {

    /** 指标回看天数（KlineDailyQryExe 同值——ma60/RSI/MACD 预热）。 */
    public static final int INDICATOR_LOOKBACK_DAYS = 120;

    private final ParquetKlineRepository indexKline;
    private final ParquetInstrumentsRepository indexInstruments;

    public IndexDailyQryExe(
            @Qualifier("parquetIndexKlineRepository") ParquetKlineRepository indexKline,
            @Qualifier("parquetIndexInstrumentsRepository")
            ParquetInstrumentsRepository indexInstruments) {
        this.indexKline = indexKline;
        this.indexInstruments = indexInstruments;
    }

    /** 单行视图：行情 + 双族指标。 */
    public record Row(KlineRow kline, TrendBasicIndicators trend,
                      OscillatorVolatilityIndicators oscillator) {
    }

    public record Result(String symbol, String name,
                         ParquetInstrumentsRepository.InstrumentRow indexInfo,
                         List<Row> rows) {
    }

    public Result query(String symbol, int days) {
        return query(symbol, null, null, days);
    }

    public Result query(String symbol, LocalDate start, LocalDate end) {
        return query(symbol, start, end, Integer.MAX_VALUE);
    }

    private Result query(String symbol, LocalDate start, LocalDate end, int days) {
        List<KlineRow> input = indexKline.readDaily(symbol, resolveLookbackStart(symbol, start, end),
                resolveWindowEnd(end));
        List<Row> rows = computeRows(input, resolveWindowStart(start, days));
        ParquetInstrumentsRepository.InstrumentRow info = indexInstruments.bySymbol(symbol)
                .orElse(null);
        String name = info != null && info.name() != null ? info.name() : symbol;
        return new Result(symbol, name, info, rows);
    }

    /**
     * 双族指标计算 + 窗口截取：input 为升序行（回看预热段）；
     * windowStart 之前不出窗（预热仅作指标前值）。
     */
    private List<Row> computeRows(List<KlineRow> input, LocalDate windowStart) {
        if (input.isEmpty()) {
            return List.of();
        }
        List<TrendBasicIndicators> trend = TrendBasicIndicatorCalculator.compute(input);
        List<OscillatorVolatilityIndicators> oscillator =
                OscillatorVolatilityIndicatorCalculator.compute(input);
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < input.size(); i++) {
            KlineRow row = input.get(i);
            if (windowStart != null && row.date().isBefore(windowStart)) {
                continue;   // 回看段仅作预热，不出窗
            }
            rows.add(new Row(row, trend.get(i), oscillator.get(i)));
        }
        return rows;
    }

    /** 回看段起点：窗口最旧日往前 LOOKBACK 个自然日（days 模式 = null 由分区面定）。 */
    private LocalDate resolveLookbackStart(String symbol, LocalDate start, LocalDate end) {
        LocalDate windowEnd = resolveWindowEnd(end);
        if (start != null) {
            return start.minusDays(INDICATOR_LOOKBACK_DAYS);
        }
        List<LocalDate> dates = indexKline.partitionDatesDesc();
        if (dates.isEmpty()) {
            return windowEnd.minusDays(INDICATOR_LOOKBACK_DAYS + 1);
        }
        int days = 2 + INDICATOR_LOOKBACK_DAYS;
        int idx = Math.min(days, dates.size() - 1);
        return dates.get(idx);
    }

    private LocalDate resolveWindowEnd(LocalDate end) {
        // M60（M52 同款口径）：窗口端点缺省用北京时间今日（UTC 容器差一天）
        return end != null ? end : MarketSessions.cnToday();
    }

    private LocalDate resolveWindowStart(LocalDate start, int days) {
        if (start != null) {
            return start;
        }
        List<LocalDate> dates = indexKline.partitionDatesDesc();
        if (dates.isEmpty() || days >= dates.size()) {
            return null;   // 全量窗口（或表空）
        }
        return dates.get(Math.min(Math.max(days, 1), dates.size()) - 1);
    }

    /** 指数名称便捷面（controller 复用；目录缺档 → symbol 兜底）。 */
    public Optional<String> displayName(String symbol) {
        return indexInstruments.bySymbol(symbol)
                .map(ParquetInstrumentsRepository.InstrumentRow::name);
    }

    /** 目录全量（controller index_info 组装）。 */
    public Map<String, ParquetInstrumentsRepository.InstrumentRow> instruments() {
        return indexInstruments.all();
    }
}
