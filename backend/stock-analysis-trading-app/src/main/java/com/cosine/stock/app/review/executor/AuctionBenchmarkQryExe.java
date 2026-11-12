package com.cosine.stock.app.review.executor;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 盘前风向标查询（上游 services/auction_benchmark.py 对偶，fuyao 专有数据）。
 *
 * <p>fuyao {@code short-term-benchmark} 给竞价名单（每日约 5~6 只，auction_pct +
 * 同花顺概念 tags）；本类在其上用<b>本地日K</b> enrich 三条真实收益（上游同语义，
 * 服务端算而不是前端算）：
 * <ul>
 *   <li>{@code day0_oc}：当日开盘买→收盘卖（小数）</li>
 *   <li>{@code day0_pct}：当日全天涨跌幅（对前收）</li>
 *   <li>{@code d1_pct}：次日收盘→收盘（最新交易日无次日为 null）</li>
 * </ul>
 * 本地缺该股/该日分区 → 对应值如实 null（不造数）。交易日回退、
 * source_unavailable / no_data 的 state 语义与 {@link DragonTigerQryExe} 一致。
 */
@Component
public class AuctionBenchmarkQryExe {

    private static final Logger log = LoggerFactory.getLogger(AuctionBenchmarkQryExe.class);
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    private static final int MAX_FALLBACK_STEPS = 10;

    private final FuyaoClient fuyao;
    private final FuyaoKeyResolver fuyaoKeys;
    private final ParquetKlineRepository dailyKline;

    public AuctionBenchmarkQryExe(FuyaoClient fuyao, FuyaoKeyResolver fuyaoKeys,
                                  ParquetKlineRepository dailyKline) {
        this.fuyao = fuyao;
        this.fuyaoKeys = fuyaoKeys;
        this.dailyKline = dailyKline;
    }

    /** 风向标响应（形状 = 前端 AuctionBenchmarkPayload）。 */
    public Map<String, Object> query(LocalDate requested) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requested_date", requested == null ? null : requested.toString());
        Optional<String> key = fuyaoKeys.resolveForCurrentUser().optional();
        if (key.isEmpty()) {
            body.put("state", "source_unavailable");
            body.put("message", "未配置 fuyao 密钥（用户/系统通道均无，设置中心数据源面）");
            return body;
        }
        List<LocalDate> tradingDays = dailyKline.partitionDatesDesc().stream()
                .sorted()
                .toList();
        LocalDate target = resolveTarget(requested, tradingDays);
        for (int step = 0; step <= MAX_FALLBACK_STEPS && target != null; step++) {
            try {
                JsonNode data = fuyao.shortTermBenchmark(key.get(), target).orElse(null);
                JsonNode items = data == null ? null : data.path("item");
                if (items == null || !items.isArray() || items.isEmpty()) {
                    target = previous(target, tradingDays);
                    continue;
                }
                LocalDate tradeDate = parseDate(data.path("date").asText(null), target);
                body.put("state", step == 0 ? "ok" : "fallback_prev");
                body.put("trade_date", tradeDate.toString());
                body.put("count", items.size());
                body.put("items", enrich(items, tradeDate, tradingDays));
                return body;
            } catch (FuyaoException e) {
                if (e.isCallerError() && target != null) {
                    target = previous(target, tradingDays);
                    continue;
                }
                log.info("auction-benchmark fetch failed: {}", SafeEcho.sanitize(e.toString()));
                body.put("state", "no_data");
                body.put("message", "风向标取数失败（上游不可达或限流）");
                return body;
            }
        }
        body.put("state", "no_data");
        body.put("message", "风向标无数据（含回退窗口内均未发布）");
        return body;
    }

    /** 目标日：显式参数直用（fuyao 支持一年内）；缺省=当日（fuyao 默认语义）。 */
    private static LocalDate resolveTarget(LocalDate requested, List<LocalDate> tradingDays) {
        if (requested != null) {
            return requested;
        }
        LocalDate today = LocalDate.now(CN);
        return tradingDays.stream()
                .filter(d -> !d.isAfter(today))
                .reduce((a, b) -> b)               // 升序流最后一个 ≤ 今日
                .orElse(today);
    }

    private static LocalDate previous(LocalDate target, List<LocalDate> tradingDays) {
        return tradingDays.stream()
                .filter(d -> d.isBefore(target))
                .reduce((a, b) -> b)
                .orElse(null);
    }

    /** item 行 → 前端条目（三条收益由本地日K补；缺数 null）。 */
    private List<Map<String, Object>> enrich(JsonNode items, LocalDate tradeDate,
                                             List<LocalDate> tradingDays) {
        LocalDate nextDay = tradingDays.stream()
                .filter(d -> d.isAfter(tradeDate))
                .findFirst()
                .orElse(null);
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            String thscode = item.path("thscode").asText(null);
            row.put("thscode", thscode);
            row.put("ticker", textOrNull(item, "ticker"));
            row.put("name", textOrNull(item, "name"));
            row.put("auction_pct", item.path("auction_pct").isNumber()
                    ? item.path("auction_pct").asDouble() : null);
            row.put("tags", toStringList(item.path("tags")));
            double[] gains = localGains(thscode, tradeDate, nextDay);
            row.put("day0_oc", nanToNull(gains[0]));
            row.put("day0_pct", nanToNull(gains[1]));
            row.put("d1_pct", nanToNull(gains[2]));
            out.add(row);
        }
        return out;
    }

    /** double 缺失哨兵 NaN → JSON null（裸 NaN 直出违反 RFC 8259，前端 JSON.parse 崩）。 */
    private static Double nanToNull(double v) {
        return Double.isNaN(v) ? null : v;
    }

    /**
     * 本地日K真实收益：{day0_oc, day0_pct, d1_pct}，任一数据缺失为 NaN→null。
     * 前收/次日缺分区（新股/停牌/本地窗口外）→ 对应位 null，不造数。
     */
    private double[] localGains(String thscode, LocalDate day0, LocalDate nextDay) {
        double[] out = {Double.NaN, Double.NaN, Double.NaN};
        if (thscode == null || thscode.isBlank()) {
            return out;
        }
        List<KlineRow> rows = dailyKline.readDaily(thscode, day0.minusDays(15),
                nextDay != null ? nextDay : day0);
        if (rows.isEmpty()) {
            return out;
        }
        rows = rows.stream().sorted(Comparator.comparing(KlineRow::date)).toList();
        KlineRow day0Row = rows.stream().filter(r -> r.date().equals(day0)).findFirst().orElse(null);
        if (day0Row == null) {
            return out;
        }
        KlineRow prev = null;
        for (KlineRow r : rows) {
            if (r.date().isBefore(day0)) {
                prev = r;
            }
        }
        if (day0Row.open() > 0) {
            out[0] = day0Row.close() / day0Row.open() - 1;
        }
        if (prev != null && prev.close() > 0) {
            out[1] = day0Row.close() / prev.close() - 1;
        }
        if (nextDay != null) {
            rows.stream().filter(r -> r.date().equals(nextDay)).findFirst()
                    .ifPresent(next -> out[2] = next.close() / day0Row.close() - 1);
        }
        return out;
    }

    private static LocalDate parseDate(String iso, LocalDate fallback) {
        try {
            return iso == null ? fallback : LocalDate.parse(iso);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static List<String> toStringList(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array.isArray()) {
            for (JsonNode n : array) {
                if (!n.isNull()) {
                    out.add(n.asText());
                }
            }
        }
        return out;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asText();
    }
}
