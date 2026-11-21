package com.cosine.stock.app.valuation;

import com.cosine.stock.domain.market.ValuationSnapshot;
import com.cosine.stock.domain.market.MarketSessions;

import com.cosine.stock.infrastructure.storage.valuation.ValuationSnapshotRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 估值缓存查询（票 M2-08）：选股估值条件的读面——每标的最新一行原始估值 +
 * 按需分位（当日值在本地观测历史的百分位），以及陈旧度判定。
 *
 * <p><b>分位口径</b>：{@code <col>_pct} = 当前值在本地近 {@link #PCT_HISTORY_LIMIT}
 * 条观测（含当日，升序）中 ≤ 当前值的占比 × 100。观测不足
 * {@link #MIN_PCT_OBSERVATIONS} 条 → null（不臆造分位）；列值本身 null → null。
 *
 * <p><b>陈旧度</b>：全表最新 trade_date 早于 {@code app.valuation.staleness-days}
 * （默认 10，墙钟语义）→ stale。取舍声明：A 股最长休市（春节法定 8 天 + 周末）
 * 约 9-10 个日历日，默认值刻意略高于其长尾，但假期最末段仍可能假阳性 stale——
 * 代价只是多余的 data_not_ready 标注与一轮空转异步刷新（不阻塞、不改数据），
 * 不引入交易日历依赖。stale 绝不阻塞选股主路径（票08 AC4）。
 */
@Component
public class ValuationQueryExe {

    /** 分位最少观测数（低于此不计算，null = 观测不足）。 */
    static final int MIN_PCT_OBSERVATIONS = 20;

    /** 分位回看观测上限（≈ 一年交易日）。 */
    static final int PCT_HISTORY_LIMIT = 250;

    private final ValuationSnapshotRepository repository;
    private final long stalenessDays;

    public ValuationQueryExe(ValuationSnapshotRepository repository,
                             @Value("${app.valuation.staleness-days:10}") long stalenessDays) {
        this.repository = repository;
        this.stalenessDays = stalenessDays;
    }

    /**
     * 单标的估值视图（票08 条件/行透出共用）。原始列直取；{@code *_pct} 列
     * 惰性计算并按视图内缓存（一次运行同一标的同一列只查一次历史）。
     */
    public static final class ValuationView {

        private final ValuationSnapshot snapshot;
        private final ValuationQueryExe exe;
        private final Map<String, Double> pctCache = new HashMap<>();

        ValuationView(ValuationSnapshot snapshot, ValuationQueryExe exe) {
            this.snapshot = snapshot;
            this.exe = exe;
        }

        /** 估值列取值：原始列（pe_ttm 等）或分位列（pe_ttm_pct 等）；null = 不可用。 */
        public Double column(String name) {
            if (name.endsWith("_pct")) {
                return percentile(name.substring(0, name.length() - "_pct".length()));
            }
            return raw(name);
        }

        private Double raw(String column) {
            return snapshot == null ? null : switch (column) {
                case "pe_ttm" -> snapshot.peTtm();
                case "pe_mrq" -> snapshot.peMrq();
                case "pb_mrq" -> snapshot.pbMrq();
                case "ps_ttm" -> snapshot.psTtm();
                case "pcf_ttm" -> snapshot.pcfTtm();
                default -> throw new IllegalArgumentException("unknown valuation column: " + column);
            };
        }

        private synchronized Double percentile(String baseColumn) {
            return pctCache.computeIfAbsent(baseColumn, column -> {
                Double current = raw(column);
                if (current == null) {
                    return null;
                }
                List<Double> history =
                        exe.repository.history(snapshot.symbol(), column, PCT_HISTORY_LIMIT);
                if (history.size() < MIN_PCT_OBSERVATIONS) {
                    return null;   // 观测不足：null（不臆造分位）
                }
                long le = history.stream().filter(v -> v <= current).count();
                return le * 100.0 / history.size();
            });
        }
    }

    /** 指定标的的视图映射（无任何观测的标的 value 为 null 视图——null 语义保留）。 */
    public Map<String, ValuationView> views(Collection<String> symbols) {
        Map<String, ValuationSnapshotRepository.ValuationRow> latest = repository.latestPerSymbol();
        Map<String, ValuationView> out = new HashMap<>();
        for (String symbol : symbols) {
            var row = latest.get(symbol);
            out.put(symbol, new ValuationView(row == null ? null : row.snapshot(), this));
        }
        return out;
    }

    /** 陈旧度判定（空表 = stale）：见类注释。 */
    public boolean stale() {
        return repository.latestDate()
                // M60（M52 同款口径）：陈旧度边界北京时间今日
                .map(day -> day.isBefore(MarketSessions.cnToday().minusDays(stalenessDays)))
                .orElse(true);
    }
}
