package com.cosine.stock.app.screener;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.springframework.stereotype.Component;

/**
 * 市场总览读面（票 M2-07）：market-snapshot 聚合 + 连板梯队（limit-ladder）。
 * 均以 enriched 最新交易日（或请求 as_of）为基准、无初筛过滤（全标的口径）；
 * enriched 缺失 → 空 rows / 空 tiers（优雅降级，不 500）。change_pct 等指标列
 * 经 {@link ScreenerMarketView}（golden 同一路径）计算，null 保留不补零。
 *
 * <p>limit-ladder [M3] 位（票 M3-02）：up 侧优先 fuyao 官方口径（涨停池/炸板池，
 * {@link LadderOfficialExe} 短 TTL 缓存 + SYSTEM 密钥链）；官方缺失（无密钥/3002
 * 未就绪/网络失败）→ 回退本地连板计数推导，顶层 source 如实标注、缺口不冒充。
 * down 侧维持本地口径（跌停池端点不在本票四族内，声明于 port-trace/工单）。
 * 竞价窗口（09:15–09:30，final 优先 live 兜底）且官方池为空 → 竞价触板标的以
 * sealed_status=pending 出行，不造行情时间（§12.11：就绪时间≠行情时间）。
 */
@Component
public class ScreenerMarketQryExe {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final ParquetEnrichedRepository enrichedRepository;
    private final ScreenerMarketView marketView;
    private final LadderOfficialExe ladderOfficial;
    private final ParquetInstrumentsRepository instruments;
    private final Clock clock;
    /** M140：扩展表显示投影（id.field spec → display 截面）。 */
    private final com.cosine.stock.app.market.executor.ExtEvaluationContext extContext;

    public ScreenerMarketQryExe(ParquetEnrichedRepository enrichedRepository,
                                ScreenerMarketView marketView,
                                LadderOfficialExe ladderOfficial,
                                ParquetInstrumentsRepository instruments,
                                Clock clock,
                                com.cosine.stock.app.market.executor.ExtEvaluationContext extContext) {
        this.enrichedRepository = enrichedRepository;
        this.marketView = marketView;
        this.ladderOfficial = ladderOfficial;
        this.instruments = instruments;
        this.clock = clock;
        this.extContext = extContext;
    }

    /**
     * GET /trading-dates（M154 对齐上游 /api/screener/trading-dates）：策略可选
     * 交易日升序——enriched 分区日期（数据实际到达的交易日，休市日无分区天然
     * 排除）≤ 今天，语义与实现见 {@link ScreenerMarketView#tradingDates}。
     */
    public List<LocalDate> tradingDates(String assetType) {
        return marketView.tradingDates(assetType);
    }

    /** GET /market-snapshot：{as_of, rows}（rows 按 symbol 升序）。 */
    public Map<String, Object> snapshot(LocalDate asOf) {
        LocalDate day = asOf != null ? asOf : enrichedRepository.latestPartitionDate();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as_of", day == null ? null : day.toString());
        List<Map<String, Object>> rows = new ArrayList<>();
        if (day != null) {
            for (var bar : dayBars(day).values()) {
                rows.add(ScreenerRows.row(bar.symbol(), bar));
            }
        }
        body.put("rows", rows);
        return body;
    }

    /**
     * GET /limit-ladder：连板梯队。direction=down 时按 consecutive_limit_downs
     * 分层（默认 up）；tiers 按 boards 降序、层内主状态→炸→断排序、同级 symbol 升序；
     * counts（up/down 双向计数）恒输出。[M3]：stocks 行增 status/sealed_status/
     * sealed_vol/is_one_word，顶层增 source/counts_raw/sealed_ready/sealed_age/
     * sealed_counts 族；既有 tiers/counts 键零回归。请求 ext_columns 附加到层内
     * 有本地 bar 的 stock 行（仅覆盖 {@link ScreenerFields} 支持列，未知列忽略）。
     *
     * <p>[M17-P2] 顶层增 {@code promotion}（连板晋级率，纯 enriched 本地口径，
     * 与 tiers 官方池口径独立——两口径可能微小出入，本块自洽）：from=1..max-1，
     * yesterday=昨日连板数==from 计数、today=今日连板数==from+1 计数、
     * rate=today/yesterday（yesterday=0 → null；连板定义保证今日 N+1 板 ⊆ 昨日 N 板）。
     * 昨日分区缺/无当日 bar → 空数组（非 null，前端零判断空态）。
     *
     * <p>[M126] 顶层增 {@code prev_as_of}（{@code < as_of} 的最近 enriched 分区日，
     * 无更早分区 → null）：断板/晋级率所用的「昨日面」就是这个分区，把它显式透出，
     * 前端「今日 vs 昨日」两面对比才不必再用设备时钟猜——猜的那个错法见 M127
     * （ConceptPage 用 {@code new Date()} 同月回绕算昨日，月末算出 2026-11-31／
     * 2026-12-30 这类不存在的日子，且「昨日」比「今日」晚三天，跃升列整列编数）。
     *
     * <p>[M126] 断板（status=failed）**以当日本地分区在位为前提**：failed 的语义是
     * 「昨日 N 板、今日已被证伪」，证伪要靠当日本地 bar。asOf 无本地分区
     *（节假日／未来日／当日分区未落盘）时 {@code dayBars} 为空，而官方池可能
     * 「成功但为空」——此时若仍拿前一分区的连板名单推 failed，就会把「没有这一天」
     * 渲染成「昨日 N 板今日全断」（实测 2026-11-22 周日：tiers 三层 30 只全 failed、
     * close 全 null、counts.up=0）。上游对空 df 直接返回空 tiers（screener.py
     * {@code if df.is_empty()}），本块取同义：无当日分区 → 不出 failed 行。
     * 官方池命中的 limit_up/broken 行是上游如实口径，照常保留。
     */
    public Map<String, Object> limitLadder(LocalDate asOf, String direction, List<String> extColumns) {
        boolean down = parseDirection(direction);
        LocalDate day = asOf != null ? asOf : enrichedRepository.latestPartitionDate();
        Map<String, StrategyBar> bars = day == null ? Map.of() : dayBars(day);

        // 本地双向 raw 计数（counts_raw 基线；down 侧 counts 恒本地口径）
        int rawUp = 0;
        int rawDown = 0;
        for (StrategyBar bar : bars.values()) {
            if (bar.consecutiveLimitUps() > 0) {
                rawUp++;
            }
            if (bar.consecutiveLimitDowns() > 0) {
                rawDown++;
            }
        }

        // 官方口径（up 侧专属；down 侧恒本地口径，不发起上游取数）：
        // 失败/未就绪 → empty → 本地回退（source 标注 local）
        Optional<LadderOfficialExe.OfficialPools> official =
                !down && day != null ? ladderOfficial.pools(day) : Optional.empty();

        Map<String, Long> prevConsec = official.isPresent()
                ? prevConsecUps(day)
                : Map.of();
        // [M126] 「昨日面」日：断板/晋级率/竞价候选所读的那个分区，显式透出
        // （前端据此做两面对比，不再用设备时钟猜；无更早分区 → null）
        LocalDate prevDay = day == null ? null : prevPartitionBefore(day);
        List<AuctionQuote> auctionQuotes = List.of();
        List<Map<String, Object>> pendingRows = List.of();
        if (official.isPresent() && !official.get().hasPoolData()
                && ladderOfficial.auctionWindowActive(day)) {
            // 竞价窗口且官方池为空：竞价触板 pending（final 优先 live 兜底在 Exe 内）
            List<String> candidates = new ArrayList<>(prevConsec.keySet());
            Collections.sort(candidates);
            auctionQuotes = ladderOfficial.auction(day, candidates).orElse(List.of());
            if (!auctionQuotes.isEmpty()) {
                // M148 翻面：声明限价（as_of==当日）优先、会话参考价现算兜底
                pendingRows = ScreenerLadderAssembler.auctionPendingRows(auctionQuotes,
                        prevConsec, day, instruments.all());
            }
        }

        List<Map<String, Object>> tiers;
        if (down) {
            tiers = ScreenerLadderAssembler.tiersOf(
                    ScreenerLadderAssembler.localRows(bars, true, "limit_down"),
                    "limit_down", "recovery");
        } else if (official.isPresent()) {
            var pools = official.get();
            List<Map<String, Object>> rows = new ArrayList<>(
                    ScreenerLadderAssembler.limitUpRows(pools.limitUps(), pools.ladderBoards(), bars));
            rows.addAll(ScreenerLadderAssembler.limitBreakRows(pools.breaks(), prevConsec, bars));
            rows.addAll(pendingRows);
            // [M126] 断板行以「当日本地分区在位」为前提：无当日 bar（节假日/未来日/
            // 当日分区未落盘）时 prevConsec 来自前一分区，推 failed 等于给一个不存在
            // 的交易日编出「昨日 N 板今日全断」。上游同义：df 空 → 空 tiers。
            if (!bars.isEmpty()) {
                rows.addAll(ScreenerLadderAssembler.failedRows(pools.limitUps(), pools.breaks(),
                        prevConsec, bars));
            }
            tiers = ScreenerLadderAssembler.tiersOf(rows, "limit_up", "broken");
        } else {
            tiers = ScreenerLadderAssembler.tiersOf(
                    ScreenerLadderAssembler.localRows(bars, false, "limit_up"),
                    "limit_up", "broken");
        }
        attachExtColumns(tiers, bars, extColumns);
        attachExtSpecs(tiers, day, extColumns);

        boolean officialMode = official.isPresent();
        int countsUp = officialMode ? official.get().limitUps().size() : rawUp;

        Map<String, Object> body = new LinkedHashMap<>();
        // 名称兜底（用户反馈 2026-09-13）：本地口径行/官方池缺失行 name 补 instruments
        // 真名——官方池仅覆盖当日涨停池，停牌/池外成员原样裸 symbol
        if (!tiers.isEmpty()) {
            List<String> allSymbols = new ArrayList<>();
            for (var t : tiers) {
                for (var st : (List<Map<String, Object>>) t.get("stocks")) {
                    if (st.get("name") == null) {
                        allSymbols.add(String.valueOf(st.get("symbol")));
                    }
                }
            }
            Map<String, String> names = allSymbols.isEmpty()
                    ? Map.of() : instruments.namesBySymbol(allSymbols);
            for (var t : tiers) {
                for (var st : (List<Map<String, Object>>) t.get("stocks")) {
                    if (st.get("name") == null) {
                        String real = names.get(String.valueOf(st.get("symbol")));
                        if (real != null && !real.isBlank()) {
                            st.put("name", real);
                        }
                    }
                }
            }
        }
        body.put("as_of", day == null ? null : day.toString());
        // [M126] 昨日面日（断板/晋级率的基准分区；无更早分区 → null）。前端据此对齐
        // 两面对比，禁止再按设备时钟推昨日（M127）。
        body.put("prev_as_of", prevDay == null ? null : prevDay.toString());
        body.put("tiers", tiers);
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("up", countsUp);
        counts.put("down", rawDown);
        body.put("counts", counts);
        // ---- [M3] 位（票 M3-02）----
        Map<String, String> source = new LinkedHashMap<>();
        source.put("up", officialMode
                ? (pendingRows.isEmpty() ? "official" : "auction")
                : "local");
        source.put("down", "local");    // 跌停池端点不在本票四族，down 恒本地口径
        body.put("source", source);
        Map<String, Object> countsRaw = new LinkedHashMap<>();
        countsRaw.put("up", rawUp);
        countsRaw.put("down", rawDown);
        body.put("counts_raw", countsRaw);
        body.put("sealed_ready", officialMode);
        body.put("sealed_age", officialMode ? sealedAgeSeconds(official.get(), day) : null);
        body.put("sealed_counts", ScreenerLadderAssembler.sealedCountsFromTiers(tiers));
        if (officialMode) {
            var pools = official.get();
            body.put("sealed_counts_up", ScreenerLadderAssembler.sealedCounts(
                    pools.limitUps().size(), pools.breaks().size(), pendingRows.size()));
        } else {
            body.put("sealed_counts_up", ScreenerLadderAssembler.sealedCounts(0, 0, 0));
        }
        body.put("sealed_counts_down", ScreenerLadderAssembler.sealedCounts(0, 0, 0));
        body.put("promotion", promotionRows(day, bars));
        return body;
    }

    /**
     * 连板晋级率行（M17-P2 / [M25-P1] 成员明细）：聚合委托
     * {@link ScreenerLadderAssembler#promotionRows}（纯静态可测）。昨日映射直接复用
     * {@link #prevConsecUps}（官方/本地两模式原本只在 official 模式读——本块恒读，
     * 多一次分区直读，本地 parquet 开销可忽略）。成员名单的 name 一次批量回填
     * （与 tiers 的 name 兜底同源；维表缺名 → 保留 symbol 不造名）。
     */
    private List<Map<String, Object>> promotionRows(LocalDate day, Map<String, StrategyBar> bars) {
        if (day == null || bars.isEmpty()) {
            return List.of();
        }
        Map<String, Long> prev = prevConsecUps(day);
        if (prev.isEmpty()) {
            return List.of();
        }
        Map<String, Long> today = new HashMap<>();
        for (Map.Entry<String, StrategyBar> e : bars.entrySet()) {
            long up = e.getValue().consecutiveLimitUps();
            if (up > 1) {
                today.put(e.getKey(), up);
            }
        }
        List<Map<String, Object>> rows = ScreenerLadderAssembler.promotionRows(prev, today);
        if (rows.isEmpty()) {
            return rows;
        }
        List<String> symbols = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            for (String side : new String[]{"promoted", "broken"}) {
                for (Object o : (List<?>) row.get(side)) {
                    symbols.add(String.valueOf(((Map<?, ?>) o).get("symbol")));
                }
            }
        }
        if (symbols.isEmpty()) {
            return rows;
        }
        Map<String, String> names = instruments.namesBySymbol(symbols);
        for (Map<String, Object> row : rows) {
            for (String side : new String[]{"promoted", "broken"}) {
                for (Object o : (List<?>) row.get(side)) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) o;
                    m.put("name", names.get(String.valueOf(m.get("symbol"))));
                }
            }
        }
        return rows;
    }

    /** sealed_age：数据就绪时间距现在的秒数（仅当日查询给出；非当日/缺失 → null，
     * TSP depth_service 同语义——历史梯队的「就绪龄」无意义）。 */
    private Long sealedAgeSeconds(LadderOfficialExe.OfficialPools pools, LocalDate day) {
        Long ts = pools.dataTimestampMs();
        if (ts == null || ts <= 0 || day == null
                || !day.equals(LocalDate.now(clock.withZone(SHANGHAI)))) {
            return null;
        }
        return Math.max(0, (clock.millis() - ts) / 1000);
    }

    /** ext_columns 附加进层内 stock 行（仅有本地 bar 的行；未知列忽略，不 500）。 */
    private static void attachExtColumns(List<Map<String, Object>> tiers,
                                         Map<String, StrategyBar> bars, List<String> extColumns) {
        if (extColumns == null || extColumns.isEmpty()) {
            return;
        }
        for (Map<String, Object> tier : tiers) {
            for (Object o : (List<?>) tier.get("stocks")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> stock = (Map<String, Object>) o;
                StrategyBar bar = bars.get(stock.get("symbol"));
                if (bar == null) {
                    continue;   // 官方池行无本地 bar（盘中当日）→ 无 ext 数据源，不加列
                }
                for (String column : extColumns) {
                    if (column.indexOf('.') < 0) {
                        ScreenerRows.putExt(stock, bar, column);
                    }
                }
            }
        }
    }

    /**
     * ext_columns 扩展表投影（M140）：{@code id.field} spec → display 截面
     * （时序分区缺失回落最新分区、snapshot 表整表最新值）以
     * {@code id__field} 键附加进层内行（天梯为展示面：未知 spec/无值静默跳过，
     * 与 bar 列「未知列忽略」同口径；spec 校验严格面在自选 enriched）。
     */
    private void attachExtSpecs(List<Map<String, Object>> tiers, LocalDate day,
                                List<String> extColumns) {
        if (extColumns == null || extColumns.isEmpty()) {
            return;
        }
        Map<String, com.cosine.stock.app.market.executor.ExtColumns.Target> specs =
                new LinkedHashMap<>();
        for (String raw : extColumns) {
            if (raw == null || raw.indexOf('.') <= 0) {
                continue;
            }
            try {
                var spec = com.cosine.stock.app.market.executor.ExtColumns.parseDisplaySpec(raw);
                if (extContext.specExists(spec.configId(), spec.field())) {
                    specs.put(com.cosine.stock.app.market.executor.ExtColumns.displayKey(
                                    spec.configId(), spec.field()),
                            new com.cosine.stock.app.market.executor.ExtColumns.Target(
                                    spec.configId(), spec.field()));
                }
            } catch (IllegalArgumentException ignored) {
                // 坏 spec 天梯面静默跳过（展示面口径；严格面在自选 enriched）
            }
        }
        if (specs.isEmpty()) {
            return;
        }
        var displaySnapshot = extContext.loadDisplay(day, specs);
        for (Map<String, Object> tier : tiers) {
            for (Object o : (List<?>) tier.get("stocks")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> stock = (Map<String, Object>) o;
                String symbol = String.valueOf(stock.get("symbol"));
                for (String key : specs.keySet()) {
                    double v = displaySnapshot.value(symbol, key);
                    if (!Double.isNaN(v)) {
                        stock.put(key, v);
                    }
                }
            }
        }
    }

    /**
     * 前一交易日（&lt; day 的最近 enriched 分区）连板计数（官方模式的 broken/failed
     * boards 与竞价候选依据；本地列直通读，不走指标重算）。
     */
    private Map<String, Long> prevConsecUps(LocalDate day) {
        LocalDate prev = prevPartitionBefore(day);
        if (prev == null) {
            return Map.of();
        }
        Map<String, Long> out = new HashMap<>();
        for (EnrichedRow row : enrichedRepository.readPartitionAll(prev)) {
            if (row.consecutiveLimitUps() > 0) {
                out.put(row.symbol(), row.consecutiveLimitUps());
            }
        }
        return out;
    }

    /** {@code < day} 的最近 enriched 分区日；无更早分区 → null（M126 顶层 prev_as_of 来源）。 */
    private LocalDate prevPartitionBefore(LocalDate day) {
        for (LocalDate partition : enrichedRepository.partitionDatesDesc()) {
            if (partition.isBefore(day)) {
                return partition;
            }
        }
        return null;
    }

    private static boolean parseDirection(String direction) {
        if (direction == null || direction.isBlank() || "up".equals(direction)) {
            return false;
        }
        if ("down".equals(direction)) {
            return true;
        }
        throw new BizException("SCREENER-005",
                "direction must be 'up' or 'down': " + direction);
    }

    /** as_of 日全标的 bar（symbol 升序；指标经窗口回看计算，当日无行的不出）。 */
    private Map<String, StrategyBar> dayBars(LocalDate day) {
        Map<String, List<StrategyBar>> windows = marketView.loadAllWindows(day);
        Map<String, StrategyBar> bars = new TreeMap<>();
        for (Map.Entry<String, List<StrategyBar>> e : windows.entrySet()) {
            StrategyWindow window = ScreenerMarketView.alignedWindow(e.getKey(), e.getValue(), day);
            if (window != null) {
                bars.put(e.getKey(), window.latest());
            }
        }
        return bars;
    }
}
