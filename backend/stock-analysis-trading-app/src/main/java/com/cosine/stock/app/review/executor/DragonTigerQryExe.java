package com.cosine.stock.app.review.executor;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 龙虎榜三榜查询（上游 services/dragon_tiger.py 对偶，fuyao 专有数据）。
 *
 * <p>聚合 {@code board_type=all|org|hot_money} 三榜为一次响应；交易日语义对齐上游：
 * <b>无目标日 → 最近本地交易日</b>（本地 kline_daily 分区序列，无任何分区才让 fuyao
 * 自取默认）；显式非交易日 fuyao 回 code=1002（caller error）→ 由本类沿本地交易日
 * 逐日回退（state=fallback_prev），而不是把异常抛给前端——前端
 * {@code DragonTigerPayload} 用 {@code state} 字段表达这一切，HTTP 恒 200。
 *
 * <p>未配置 fuyao 密钥 → {@code state=source_unavailable}（复盘页降级提示卡片），
 * 同样不是错误。取数失败 → {@code state=no_data}。历史日按目标日参数直查 fuyao
 * （支持一年内），本部署不做跨请求缓存（上游有按日缓存，属便利性优化非契约）。
 *
 * <p>M17-P1 行级增强：{@code concept_list}（fuyao 原样透传）+ {@code prev_boards}/
 * {@code ladder_note}（本地 enriched 今日+昨日两分区推导的连板状态标注，口径见
 * {@link #ladderNote}；enriched 缺分区 fail-open 置 null，主榜数据不受影响）。
 */
@Component
public class DragonTigerQryExe {

    private static final Logger log = LoggerFactory.getLogger(DragonTigerQryExe.class);
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    /** 非交易日回退最多步数（上游语义：上一期；连假不会超过 10 天）。 */
    private static final int MAX_FALLBACK_STEPS = 10;
    private static final String[] BOARDS = {"all", "org", "hot_money"};

    private final FuyaoClient fuyao;
    private final FuyaoKeyResolver fuyaoKeys;
    private final ParquetKlineRepository dailyKline;
    private final ParquetInstrumentsRepository instruments;
    private final ParquetEnrichedRepository enriched;

    public DragonTigerQryExe(FuyaoClient fuyao, FuyaoKeyResolver fuyaoKeys,
                             ParquetKlineRepository dailyKline,
                             ParquetInstrumentsRepository instruments,
                             ParquetEnrichedRepository enriched) {
        this.fuyao = fuyao;
        this.fuyaoKeys = fuyaoKeys;
        this.dailyKline = dailyKline;
        this.instruments = instruments;
        this.enriched = enriched;
    }

    /**
     * 连板状态对：prev=昨日连板数 / today=今日连板数；null = 对应分区缺或行不在盘。
     * [M19] recent3BoardDays = 近 3 交易日（T-2/T-1/T 含今日）涨停日计数——「3天2板」
     * 窗口口径的原料（分区缺按缺日不计，窗口不完整如实降级）。
     */
    record LadderInfo(Integer prevBoards, Integer todayBoards, Integer recent3BoardDays) {
    }

    /** 三榜聚合响应（形状 = 前端 DragonTigerPayload；state 见类注释）。 */
    public Map<String, Object> query(LocalDate requested) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requested_date", requested == null ? null : requested.toString());
        Optional<String> key = fuyaoKeys.resolveForCurrentUser().optional();
        if (key.isEmpty()) {
            body.put("state", "source_unavailable");
            body.put("message", "未配置 fuyao 密钥（用户/系统通道均无，设置中心数据源面）");
            return body;
        }
        LocalDate target = resolveTarget(requested);
        Map<String, String> tickerToSymbol = tickerIndex();
        FuyaoException lastError = null;
        for (int step = 0; step <= MAX_FALLBACK_STEPS && target != null; step++) {
            try {
                JsonNode all = fuyao.dragonTigerList(key.get(), "all", target).orElse(null);
                if (all == null || isEmptyBoard(all)) {
                    target = previousTradingDay(target);
                    continue;
                }
                JsonNode org = fuyao.dragonTigerList(key.get(), "org", target).orElse(null);
                JsonNode hot = fuyao.dragonTigerList(key.get(), "hot_money", target).orElse(null);
                body.put("state", step == 0 ? "ok" : "fallback_prev");
                body.put("trade_date", target.toString());
                Map<String, LadderInfo> ladder = ladderIndex(target);
                body.put("all", boardSection(all, false, tickerToSymbol, ladder));
                body.put("org", org == null ? null : boardSection(org, false, tickerToSymbol, ladder));
                body.put("hot_money", hot == null ? null : boardSection(hot, true, tickerToSymbol, ladder));
                return body;
            } catch (FuyaoException e) {
                // code=1002 非交易日等调用方错误 → 上一交易日重试；其余原样归类 no_data
                if (e.isCallerError() && target != null) {
                    lastError = e;
                    target = previousTradingDay(target);
                    continue;
                }
                log.info("dragon-tiger fetch failed: {}", SafeEcho.sanitize(e.toString()));
                body.put("state", "no_data");
                body.put("message", "龙虎榜取数失败（上游不可达或限流）");
                return body;
            }
        }
        body.put("state", "no_data");
        body.put("message", lastError != null
                ? "龙虎榜无数据（含回退窗口内均未发布）"
                : "本地无交易日分区可定位目标日");
        return body;
    }

    /** 目标日：显式参数优先；否则 ≤ 今日的最近本地交易日（分区序列）。 */
    private LocalDate resolveTarget(LocalDate requested) {
        if (requested != null) {
            return requested;
        }
        LocalDate today = LocalDate.now(CN);
        return dailyKline.partitionDatesDesc().stream()
                .filter(d -> !d.isAfter(today))
                .findFirst()
                .orElse(null);
    }

    /** 上一本地交易日（分区序列降序里严格早于 target 的最近一个）。 */
    private LocalDate previousTradingDay(LocalDate target) {
        return dailyKline.partitionDatesDesc().stream()
                .filter(d -> d.isBefore(target))
                .findFirst()
                .orElse(null);
    }

    private static boolean isEmptyBoard(JsonNode data) {
        JsonNode items = data.path("stock_items");
        return !items.isArray() || items.isEmpty();
    }

    /** fuyao data 容器 → 前端榜段（thscode null 时按 ticker 从标的维表归一）。 */
    private Map<String, Object> boardSection(JsonNode data, boolean hotMoney,
                                             Map<String, String> tickerToSymbol,
                                             Map<String, LadderInfo> ladder) {
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("trade_date", textOrNull(data, "trade_date"));
        section.put("count", intOr(data, "count"));
        section.put("stock_count", intOr(data, "stock_count"));
        if (hotMoney) {
            List<Map<String, Object>> rows = new ArrayList<>();
            JsonNode items = data.path("hot_money_items");
            if (items.isArray()) {
                for (JsonNode item : items) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("name", textOrNull(item, "name"));
                    row.put("buying", doubleOr(item, "buying"));
                    row.put("rows", stockItems(item.path("rows"), tickerToSymbol, ladder));
                    rows.add(row);
                }
            }
            section.put("hot_money_items", rows);
        } else {
            section.put("stock_items", stockItems(data.path("stock_items"), tickerToSymbol, ladder));
        }
        return section;
    }

    private List<Map<String, Object>> stockItems(JsonNode items, Map<String, String> tickerToSymbol,
                                                 Map<String, LadderInfo> ladder) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!items.isArray()) {
            return rows;
        }
        for (JsonNode item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            String thscode = textOrNull(item, "thscode");
            String ticker = textOrNull(item, "ticker");
            String symbol = thscode != null ? thscode : tickerToSymbol.get(ticker);
            row.put("thscode", symbol);
            row.put("ticker", ticker);
            row.put("name", textOrNull(item, "name"));
            row.put("change", doubleOr(item, "change"));
            row.put("net_value", doubleOr(item, "net_value"));
            row.put("net_rate", doubleOr(item, "net_rate"));
            row.put("buy_value", doubleOr(item, "buy_value"));
            row.put("sell_value", doubleOr(item, "sell_value"));
            row.put("hot_rank", intOr(item, "hot_rank"));
            List<String> concepts = conceptNames(item);
            row.put("concept_list", concepts.isEmpty() ? null : concepts);
            LadderInfo li = symbol == null ? null : ladder.get(symbol);
            row.put("prev_boards", li == null ? null : li.prevBoards());
            row.put("ladder_note", li == null ? null
                    : ladderNote(li.prevBoards(), li.todayBoards(), li.recent3BoardDays()));
            rows.add(row);
        }
        return rows;
    }

    /**
     * 连板状态索引：今日 + 昨日 + 前日三分区 enriched 的 symbol→连板数合并
     * （[M19] 三分区支撑「3天2板」窗口口径）。三侧皆空（含读失败）→ 空表
     * （全行 ladder 字段降级 null）。
     */
    private Map<String, LadderInfo> ladderIndex(LocalDate target) {
        Map<String, Integer> prev = boardsOf(previousTradingDay(target));
        Map<String, Integer> today = boardsOf(target);
        LocalDate prev2Date = previousTradingDay(previousTradingDay(target));
        Map<String, Integer> prev2 = boardsOf(prev2Date);
        if (prev.isEmpty() && today.isEmpty() && prev2.isEmpty()) {
            return Map.of();
        }
        Map<String, LadderInfo> out = new java.util.HashMap<>();
        var syms = new java.util.HashSet<String>(prev.keySet());
        syms.addAll(today.keySet());
        syms.addAll(prev2.keySet());
        for (String sym : syms) {
            int k = upDays(today.get(sym)) + upDays(prev.get(sym)) + upDays(prev2.get(sym));
            out.put(sym, new LadderInfo(prev.get(sym), today.get(sym), k));
        }
        return out;
    }

    /** 单日涨停判定（连板数>0 即该日涨停；null=分区缺/行缺 → 不计）。 */
    private static int upDays(Integer boards) {
        return boards != null && boards > 0 ? 1 : 0;
    }

    /** 单分区 symbol→连板数（仅 >0 行入表；读失败 fail-open 空表，主榜不受影响）。 */
    private Map<String, Integer> boardsOf(LocalDate date) {
        if (date == null) {
            return Map.of();
        }
        try {
            Map<String, Integer> out = new java.util.HashMap<>();
            for (EnrichedRow r : enriched.readPartitionAll(date)) {
                if (r.consecutiveLimitUps() > 0) {
                    out.put(r.symbol(), (int) r.consecutiveLimitUps());
                }
            }
            return out;
        } catch (RuntimeException e) {
            log.info("enriched partition {} unavailable, ladder fields degraded: {}",
                    date, SafeEcho.sanitize(e.toString()));
            return Map.of();
        }
    }

    /**
     * 口径化连板标注（对齐开盘啦行内形态）：今日板优先——1 板「首板」、N 板
     * 「N连板」（连续口径优先于窗口口径：2 连板必然也是 3 天 2 板，连续标签更
     * 准确）；今日首板且近 3 日涨停日数 ≥2 → 「3天{k}板」窗口口径（[M19]，
     * k=2——首板意味着昨日未板）；今日未板（或今日分区缺）而昨日有板 →
     * 「昨日首板」/「昨N连板」（断板暗示；今日分区缺时仅述昨日事实，不推测
     * 今日）。皆无板 → null。
     */
    static String ladderNote(Integer prevBoards, Integer todayBoards, Integer recent3BoardDays) {
        if (todayBoards != null && todayBoards > 0) {
            if (todayBoards == 1 && recent3BoardDays != null && recent3BoardDays >= 2) {
                return "3天" + recent3BoardDays + "板";
            }
            return todayBoards == 1 ? "首板" : todayBoards + "连板";
        }
        if (prevBoards != null && prevBoards > 0) {
            return prevBoards == 1 ? "昨日首板" : "昨" + prevBoards + "连板";
        }
        return null;
    }

    /** fuyao concept_list[].name → 字符串列表（缺/空 → 空表，调用方置 null）。 */
    private static List<String> conceptNames(JsonNode item) {
        JsonNode arr = item.path("concept_list");
        if (!arr.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String name = n.path("name").asText(null);
            if (name != null && !name.isBlank()) {
                out.add(name);
            }
        }
        return out;
    }

    /** ticker → symbol 索引（一次构建整榜复用；退市整理期股/B 股 thscode 归一源）。 */
    private Map<String, String> tickerIndex() {
        Map<String, String> out = new LinkedHashMap<>();
        instruments.all().forEach((symbol, row) -> {
            if (row.code() != null) {
                out.putIfAbsent(row.code(), symbol);
            }
        });
        return out;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asText();
    }

    private static Double doubleOr(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asDouble();
    }

    private static Integer intOr(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asInt();
    }
}
