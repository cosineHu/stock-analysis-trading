package com.cosine.stock.app.backtest;

import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 后复权（hfq）因子面（M150，上游 {@code backtest/price_basis.py}
 * {@code BackwardAdjustment} 的 Java 对偶）。
 *
 * <p>两把标尺，取自同一份 adj_factor 事件表（本仓存单事件 {@code ex_factor}，
 * 累积链在读取侧构建——上游以 {@code cum}/{@code total} 两列直接落盘，数学等价）：
 * <ul>
 *   <li>{@code total(symbol) = ∏ 全部事件 ex_factor}：常数缩放。面板价 × total
 *       = 后复权价（历史价抬到最新基准）。因窗口内是常数，指标（MA/极值/成交流）
 *       线性同步缩放，<b>面板在缩放前还是后算指标等价</b>——本仓选择先缩放再算
 *       （与上游 {@code load_panel_for_backtest} 同序），避免任何「一半缩放一半不缩」；</li>
 *   <li>{@code scale(symbol, date) = cum_t = total × forwardFactor(date)}：
 *       累计因子。交易所口径价 = 面板价 ÷ scale——整手取整、逐笔成交价展示必须
 *       回到这一口径，否则 100 股一手的约束被缩放破坏。</li>
 * </ul>
 *
 * <p>无事件标的：total = 1、scale = 1（上游 {@code by_symbol.get(symbol, 1.0)}
 * 同义）；因子缺行不造数。资产面（stock / etf）各读各的因子表。
 */
@Component
public class BackwardAdjustmentFactors {

    private final ParquetAdjFactorRepository stockFactors;
    private final ParquetAdjFactorRepository etfFactors;

    @Autowired
    public BackwardAdjustmentFactors(
            @Qualifier("parquetAdjFactorRepository") ParquetAdjFactorRepository stockFactors,
            @Qualifier("parquetEtfAdjFactorRepository") ParquetAdjFactorRepository etfFactors) {
        this.stockFactors = stockFactors;
        this.etfFactors = etfFactors;
    }

    /** 读一次因子表 → 不可变快照（total 表 + 逐标的因子序列）。 */
    public Snapshot load(String assetType) {
        ParquetAdjFactorRepository repo = "etf".equals(assetType) ? etfFactors : stockFactors;
        Map<String, List<AdjustmentFactor>> bySymbol = repo.readAllGroupedBySymbol();
        Map<String, Double> totals = new HashMap<>(bySymbol.size());
        for (Map.Entry<String, List<AdjustmentFactor>> entry : bySymbol.entrySet()) {
            double total = 1.0;
            for (AdjustmentFactor factor : entry.getValue()) {
                total *= factor.exFactor();
            }
            totals.put(entry.getKey(), total);
        }
        return new Snapshot(totals, bySymbol);
    }

    /** 因子快照：常数缩放 + 逐日累计因子。 */
    public static final class Snapshot {

        private final Map<String, Double> totals;
        private final Map<String, List<AdjustmentFactor>> factors;

        Snapshot(Map<String, Double> totals, Map<String, List<AdjustmentFactor>> factors) {
            this.totals = Map.copyOf(totals);
            this.factors = Map.copyOf(factors);
        }

        /** 后复权常数缩放（面板价 × total = 后复权价）；无事件 = 1.0。 */
        public double total(String symbol) {
            Double total = totals.get(symbol);
            return total == null || !(total > 0) ? 1.0 : total;
        }

        /** 累计因子 cum_t（交易所口径 = 面板价 ÷ scale）；无事件 = 1.0。 */
        public double scale(String symbol, LocalDate date) {
            List<AdjustmentFactor> events = factors.get(symbol);
            if (events == null || events.isEmpty()) {
                return 1.0;
            }
            return total(symbol) * ForwardAdjustmentCalculator.forwardFactor(events, date);
        }

        /** 是否完全没有除权事件（true = 两把标尺恒 1，可跳过全部缩放）。 */
        public boolean empty() {
            return factors.isEmpty();
        }
    }
}
