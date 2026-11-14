package com.cosine.stock.app.watchlist;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.kline.executor.DailyKlineSyncExe;
import com.cosine.stock.app.kline.executor.EnrichedUpdateExe;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 自选缺数显式补齐（上游 api/watchlist.py {@code /prepare} + services/
 * daily_bootstrap.prepare 对偶）。
 *
 * <p>前端（useWatchlistPrepare）只对 close 缺失的自选标的、按 50 一批 POST 本面；
 * 语义逐步镜像上游：
 * <ul>
 *   <li>symbols 去空白去重后必须 1–50 且全部在<b>当前用户已保存自选</b>内，
 *       否则整请求 400（"仅支持补齐已加入自选的标的"）——防止本面被当万能取数口。</li>
 *   <li>真做：批拉日K（{@link DailyKlineSyncExe}，30 根窗口同盘后管道口径）
 *       落盘后按标的回读本地分区定 status：有行 → ready，无行 → no_data；
 *       取数通道异常（无密钥/上游失败）→ 全批 failed（诚实原因，不造数）。</li>
 *   <li>ready 之后重算 enriched（{@link EnrichedUpdateExe}）——前端拿到 ready
 *       会立即失效 watchlist-enriched / kline 查询，enriched 表必须已有新行。
 *       enriched 重算失败只降级 WARN（日K 已落盘，ready 判定不回收）。</li>
 * </ul>
 *
 * <p>{@code unsupported}/{@code busy} 状态本部署不产出：tick-stock 通道对全部
 * A 股标的同权（无按标的源能力探测面），补齐同步执行（无后台队列争用面）。
 */
@Component
public class WatchlistPrepareExe {

    private static final Logger log = LoggerFactory.getLogger(WatchlistPrepareExe.class);
    /** 与盘后管道 kline-sync 同窗口（PostMarketPipeline.KLINE_BACKFILL_DAYS）。 */
    static final int BACKFILL_BARS = 30;

    private final WatchlistExe watchlist;
    private final DailyKlineSyncExe dailyKlineSync;
    private final EnrichedUpdateExe enrichedUpdate;
    private final ParquetKlineRepository kline;

    public WatchlistPrepareExe(WatchlistExe watchlist, DailyKlineSyncExe dailyKlineSync,
                               EnrichedUpdateExe enrichedUpdate, ParquetKlineRepository kline) {
        this.watchlist = watchlist;
        this.dailyKlineSync = dailyKlineSync;
        this.enrichedUpdate = enrichedUpdate;
        this.kline = kline;
    }

    /** POST /api/watchlist/prepare → {results:[{symbol,status,message}]}。 */
    public List<Map<String, Object>> prepare(List<String> requested) {
        if (requested == null || requested.isEmpty() || requested.size() > 50) {
            throw new BizException("WATCHLIST-PREP-002", "symbols 须为 1～50 个");
        }
        List<String> selected = new ArrayList<>(new LinkedHashSet<>(
                requested.stream().map(String::strip).filter(s -> !s.isEmpty()).toList()));
        if (selected.isEmpty() || selected.size() > 50) {
            throw new BizException("WATCHLIST-PREP-002", "symbols 须为 1～50 个");
        }
        Set<String> saved = new LinkedHashSet<>();
        for (Map<String, Object> entry : watchlist.listEntries()) {
            Object symbol = entry.get("symbol");
            if (symbol != null) {
                saved.add(Thscode.normalize(String.valueOf(symbol)));
            }
        }
        for (String symbol : selected) {
            if (!saved.contains(Thscode.normalize(symbol))) {
                throw new BizException("WATCHLIST-PREP-001", "仅支持补齐已加入自选的标的");
            }
        }
        String fetchError = null;
        try {
            dailyKlineSync.sync(selected, BACKFILL_BARS);
        } catch (RuntimeException e) {
            fetchError = SafeEcho.sanitize(e.toString());
            log.info("watchlist prepare fetch failed: {}", fetchError);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        List<String> ready = new ArrayList<>();
        for (String symbol : selected) {
            if (fetchError != null) {
                results.add(row(symbol, "failed", "日K补齐失败，请检查数据源或稍后重试"));
                continue;
            }
            boolean hasData = !kline.readDaily(Thscode.normalize(symbol), BACKFILL_BARS).isEmpty();
            if (hasData) {
                ready.add(symbol);
                results.add(row(symbol, "ready", ""));
            } else {
                results.add(row(symbol, "no_data",
                        "数据源未返回该标的日K，可稍后重试或检查数据源支持范围"));
            }
        }
        if (!ready.isEmpty()) {
            try {
                enrichedUpdate.sync(ready);
            } catch (RuntimeException e) {
                log.warn("watchlist prepare enriched recompute failed: {}",
                        SafeEcho.sanitize(e.toString()));
            }
        }
        return results;
    }

    private static Map<String, Object> row(String symbol, String status, String message) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("symbol", symbol);
        m.put("status", status);
        m.put("message", message);
        return m;
    }
}
