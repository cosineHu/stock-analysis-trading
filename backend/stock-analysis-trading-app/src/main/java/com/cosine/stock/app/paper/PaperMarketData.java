package com.cosine.stock.app.paper;

import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 模拟盘行情读取缝（票02；对偶上游 paper.py:840-925 行情读取面）：
 *
 * <ul>
 *   <li><b>只用原始价</b>：个股/ETF raw OHLC（{@code kline_daily} /
 *       {@code kline_etf_daily}，javadoc 明写未复权）；绝不取 enriched 前复权
 *       视图——成交定价/涨跌停限价的前收必须原始口径（spec 关键决定 4）；</li>
 *   <li>{@code prevClose} = day 之前最近一个<b>有数据</b>分区的 raw close
 *       （严格 &lt; day，上游 _prev_close :865-883 语义；分区倒序探测，封顶
 *       15 个分区防长停牌全扫）；无 → 空（新股/数据缺失跳过涨跌停检查，
 *       上游同语义）；</li>
 *   <li>{@code lastClose} = 最新有数据分区的 raw close（amount 折算参考价，
 *       api/paper.py:72-90 _last_close 同语义）；</li>
 *   <li>{@code indexClose} = {@code kline_index_daily} 000300.SH 当日收盘
 *       （基准对比；分区缺失 → 空，nav 行 benchmark_close=null 不造数）；</li>
 *   <li>{@code factorOn} = {@code adj_factor} 的当日 ex_factor（&gt;0 才算
 *       事件）；ETF 复权文件（adj_factor_etf）本仓无数据面 → 恒空（spec
 *       偏差登记：ETF 除权不处理）。</li>
 * </ul>
 *
 * <p>单测通过子类覆写注入内存 bar（无 parquet 依赖）。
 */
@Component
public class PaperMarketData {

    private static final Logger log = LoggerFactory.getLogger(PaperMarketData.class);
    /** 基准指数（上游 _index_close :886-903 硬编码同款）。 */
    public static final String BENCHMARK_SYMBOL = "000300.SH";
    private static final int MAX_PREV_PROBES = 15;

    private final ParquetKlineRepository stocks;
    private final ParquetKlineRepository etf;
    private final ParquetKlineRepository index;
    private final ParquetAdjFactorRepository adjFactor;

    public PaperMarketData(@Qualifier("parquetKlineRepository")
                           ParquetKlineRepository parquetKlineRepository,
                           @Qualifier("parquetEtfKlineRepository")
                           ParquetKlineRepository parquetEtfKlineRepository,
                           @Qualifier("parquetIndexKlineRepository")
                           ParquetKlineRepository parquetIndexKlineRepository,
                           ParquetAdjFactorRepository parquetAdjFactorRepository) {
        this.stocks = parquetKlineRepository;
        this.etf = parquetEtfKlineRepository;
        this.index = parquetIndexKlineRepository;
        this.adjFactor = parquetAdjFactorRepository;
    }

    /** 当日 raw bar 的 (open, close)；无数据 → 空（read_daily_bar :845-862 同语义）。 */
    public Optional<double[]> dailyBar(String symbol, String assetType, LocalDate day) {
        List<KlineRow> rows = repo(assetType).readDaily(symbol, day, day);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        KlineRow row = rows.get(0);
        return Optional.of(new double[]{row.open(), row.close()});
    }

    /** day 之前最近有数据分区的 raw close（严格 &lt; day）；无 → null。 */
    public Double prevClose(String symbol, String assetType, LocalDate beforeDay) {
        List<LocalDate> partitions = repo(assetType).partitionDatesDesc();
        int probed = 0;
        for (LocalDate date : partitions) {
            if (!date.isBefore(beforeDay)) {
                continue;
            }
            List<KlineRow> rows = repo(assetType).readDaily(symbol, date, date);
            if (!rows.isEmpty()) {
                return rows.get(rows.size() - 1).close();
            }
            if (++probed >= MAX_PREV_PROBES) {
                break;
            }
        }
        return null;
    }

    /** 最新有数据分区的 raw close（amount 折算参考价）；无 → null。 */
    public Double lastClose(String symbol, String assetType) {
        List<LocalDate> partitions = repo(assetType).partitionDatesDesc();
        int probed = 0;
        for (LocalDate date : partitions) {
            List<KlineRow> rows = repo(assetType).readDaily(symbol, date, date);
            if (!rows.isEmpty()) {
                return rows.get(rows.size() - 1).close();
            }
            if (++probed >= 5) {
                break;
            }
        }
        return null;
    }

    /** 指定资产类型的持仓集合批量读取最近 raw close；缺失行情不补值。 */
    public Map<String, Double> latestCloses(Set<String> symbols, String assetType) {
        try {
            return repo(assetType).readLatestCloseBySymbol(symbols);
        } catch (Exception e) {
            log.warn("paper latest closes read failed: {}", SafeEcho.sanitize(e.toString()));
            return Map.of();
        }
    }

    /** 沪深300 当日 raw close；指数分区缺失/无该日 → null（不造数）。 */
    public Double indexClose(LocalDate day) {
        try {
            List<KlineRow> rows = index.readDaily(BENCHMARK_SYMBOL, day, day);
            return rows.isEmpty() ? null : rows.get(rows.size() - 1).close();
        } catch (Exception e) {
            log.warn("paper index close read failed: {}",
                    SafeEcho.sanitize(e.toString()));
            return null;
        }
    }

    /** symbol 在 day 的除权因子（&gt;0）；无文件/无当日事件/ETF → null（:906-925 同语义）。 */
    public Double factorOn(String symbol, String assetType, LocalDate day) {
        if ("etf".equals(assetType)) {
            return null;   // adj_factor_etf 数据面未建——诚实空，不处理 ETF 除权
        }
        try {
            return adjFactor.read(symbol).stream()
                    .filter(f -> day.equals(f.tradeDate()) && f.exFactor() > 0)
                    .max(Comparator.comparing(AdjustmentFactor::tradeDate))
                    .map(AdjustmentFactor::exFactor)
                    .orElse(null);
        } catch (Exception e) {
            log.warn("paper factor read failed {}: {}",
                    symbol, SafeEcho.sanitize(e.toString()));
            return null;
        }
    }

    private ParquetKlineRepository repo(String assetType) {
        return "etf".equals(assetType) ? etf : stocks;
    }
}
