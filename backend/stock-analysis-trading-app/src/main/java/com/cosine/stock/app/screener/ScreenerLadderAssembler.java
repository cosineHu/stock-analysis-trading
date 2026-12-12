package com.cosine.stock.app.screener;

import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.market.LimitBreakPoolEntry;
import com.cosine.stock.domain.market.LimitUpPoolEntry;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * limit-ladder [M3] 位纯组装（票 M3-02）：官方池/竞价行 × 本地 bar → 契约行。
 * 状态词汇（spec 词汇表）：status = limit_up/broken/failed（down 侧本地口径仅
 * limit_down——recovery/止跌需 broken/recovery 信号面，本票无数据源不出）；
 * sealed_status = real/fake/pending。
 *
 * <p>口径原则：官方池命中的字段（name/close/change_pct/boards/sealed_vol）用官方值；
 * 本地只补官方缺失（failed 行 boards=前日连板+1、is_one_word 的 OHLC 依据）。来源
 * 标注由调用方写入顶层 source；缺口保持 null，不冒充官方、不补零。
 *
 * <p>行模型：内部键 {@code _boards} 承载梯队层级，{@link #tiersOf} 分组时消费移除。
 */
public final class ScreenerLadderAssembler {

    /** 竞价触板容差（元）：与 LimitStreakCalculator.TOUCH_TOLERANCE 同口径。 */
    public static final double TOUCH_TOLERANCE = 0.005;

    private ScreenerLadderAssembler() {
    }

    /**
     * 契约行（LimitLadderStock 键序：票07 既有键在前，[M3] 键在后；ext 列由调用方
     * 在有本地 bar 时追加）。sealed_status/sealed_vol 传 null = 无封单口径源（降级，
     * 不补零不冒充）；is_one_word 传 null = 无法判定（本地 bar 缺失，禁止以 false 冒充）。
     */
    public static Map<String, Object> stockRow(String symbol, String name, Double close,
                                               Double changePct, long consecUp, long consecDown,
                                               String status, String sealedStatus, Double sealedVol,
                                               Boolean isOneWord, int boards) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", symbol);
        row.put("name", name);
        row.put("close", close);
        row.put("change_pct", changePct);
        row.put("consecutive_limit_ups", consecUp);
        row.put("consecutive_limit_downs", consecDown);
        row.put("status", status);
        row.put("sealed_status", sealedStatus);
        row.put("sealed_vol", sealedVol);
        row.put("is_one_word", isOneWord);
        row.put("_boards", boards);
        return row;
    }

    /**
     * is_one_word（TSP _one_word_limit_expr 镜像）：一字板 = 收盘价 &gt; 0 且
     * open==high==low==close。仅主状态行（limit_up/limit_down）调用；
     * 无本地 bar（盘中当日分区未落盘）→ null（无法判定，不以 false 冒充）。
     */
    public static Boolean isOneWord(StrategyBar bar) {
        if (bar == null) {
            return null;
        }
        double close = bar.close();
        return close > 0
                && bar.open() == bar.high()
                && bar.high() == bar.low()
                && bar.low() == close;
    }

    /**
     * 涨停池行：官方口径（name/close/change_pct/boards=continue_day_cnt；
     * continue_day_cnt 缺失以天梯同代码 board_num 兜底、再兜 1——池成员至少首板）。
     * consecutive_limit_ups=官方连板数、sealed_status=real、sealed_vol=封单额 seal_money。
     */
    /**
     * 官方池行缺价兜底（用户反馈 2026-09-13：/m/ 梯队部分行「——」）：官方池覆盖
     * 成员（含停牌/池外续板成员）lastPrice/changePct 可为 null——本地当日 bar 在位
     * 时回填 close/change_pct（bar.changePct 为小数 ×100 转百分数，四舍五入 2 位
     * 与官方值同精度）；本地亦无 bar（真停牌无行情）→ 保持 null 如实。
     */
    private static Double fallbackClose(StrategyBar bar) {
        return bar == null ? null : bar.close();
    }

    private static Double fallbackPct(StrategyBar bar) {
        return bar == null || bar.changePct() == null
                ? null : Math.round(bar.changePct() * 100_00.0) / 100.0;
    }

    public static List<Map<String, Object>> limitUpRows(List<LimitUpPoolEntry> ups,
                                                        Map<String, Integer> ladderBoards,
                                                        Map<String, StrategyBar> bars) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (LimitUpPoolEntry e : ups) {
            Integer boards = e.continueDayCnt() != null
                    ? e.continueDayCnt()
                    : ladderBoards.get(e.thscode());
            int resolved = boards != null && boards > 0 ? boards : 1;
            StrategyBar bar = bars.get(e.thscode());
            rows.add(stockRow(e.thscode(), e.name(),
                    e.lastPrice() != null ? e.lastPrice() : fallbackClose(bar),
                    e.changePct() != null ? e.changePct() : fallbackPct(bar),
                    resolved, 0, "limit_up", "real", e.sealMoney(),
                    isOneWord(bar), resolved));
        }
        return rows;
    }

    /**
     * 炸板池行：status=broken、sealed_status=fake（炸板即假涨停——真封者在池内为 real）。
     * boards = 前日本地连板 + 1（该层级晋级失败；前日数据缺失 → 1，TSP prev_c 兜底同义）。
     * sealed_vol 无口径（炸板无封单）→ null。
     */
    public static List<Map<String, Object>> limitBreakRows(List<LimitBreakPoolEntry> breaks,
                                                           Map<String, Long> prevConsecUp,
                                                           Map<String, StrategyBar> bars) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (LimitBreakPoolEntry e : breaks) {
            long prev = prevConsecUp.getOrDefault(e.thscode(), 0L);
            StrategyBar bar = bars.get(e.thscode());
            rows.add(stockRow(e.thscode(), e.name(),
                    e.lastPrice() != null ? e.lastPrice() : fallbackClose(bar),
                    e.changePct() != null ? e.changePct() : fallbackPct(bar),
                    0, 0, "broken", "fake", null, isOneWord(bar),
                    (int) Math.min(prev + 1, Integer.MAX_VALUE)));
        }
        return rows;
    }

    /**
     * 盘中生效涨停价（M148 翻面，上游 49d8df40b 同口径）：① 维表声明价优先——
     * instruments {@code as_of} 与交易日一致且 0 &lt; 价 &lt; 10000 哨兵（交易所
     * 权威值；≥10000 = 新股无涨跌幅限制占位 → null 不判定）；② 回退会话参考价
     * 现算（quote preClose，PriceLimits 整数分半进位）；③ 参考价缺失/非法 →
     * null——<b>不落合成回退</b>（历史复权因子无法证明当日除权参考价，上游同
     * 理由删除 close_right/raw_close 型合成参考）。跌停侧无盘中消费面（auction
     * 触板/封单只判 up），不设对偶。
     */
    public static Double effectiveLimitUp(String symbol, LocalDate day, String name,
                                          Double sessionPreClose,
                                          ParquetInstrumentsRepository.InstrumentRow inst) {
        if (inst != null && inst.asOf() != null && inst.asOf().equals(day.toString())
                && inst.limitUp() != null) {
            double declared = inst.limitUp();
            if (declared >= 10000.0) {
                return null;   // 无涨跌幅限制占位（新股窗口）
            }
            if (declared > 0) {
                return declared;
            }
        }
        if (sessionPreClose == null || !Double.isFinite(sessionPreClose) || sessionPreClose <= 0) {
            return null;
        }
        double pct = PriceLimits.priceLimitPct(symbol, day,
                PriceLimits.isRiskWarningName(name == null ? "" : name));
        return PriceLimits.limitPrice(sessionPreClose, pct, true);
    }

    /**
     * 竞价触板 pending 行（竞价窗口口径源）：竞价价触及生效涨停价
     * （{@link #effectiveLimitUp} ± {@value #TOUCH_TOLERANCE} 元容差）→
     * status=limit_up + sealed_status=pending（未落定，不冒充 real）；
     * boards = 前日连板 + 1。前日无本地连板（不在梯队视野）、竞价价缺失或
     * 生效涨停价不可得（无声明价且无会话参考价）→ 不出行（不臆造）。
     */
    public static List<Map<String, Object>> auctionPendingRows(List<AuctionQuote> quotes,
                                                               Map<String, Long> prevConsecUp,
                                                               LocalDate asOf,
                                                               Map<String, ParquetInstrumentsRepository.InstrumentRow> instruments) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AuctionQuote q : quotes) {
            long prev = prevConsecUp.getOrDefault(q.thscode(), 0L);
            if (prev <= 0 || q.auctionPrice() == null || q.auctionPrice() <= 0) {
                continue;
            }
            Double limitUp = effectiveLimitUp(q.thscode(), asOf, q.name(), q.preClosePrice(),
                    instruments.get(q.thscode()));
            if (limitUp == null) {
                continue;
            }
            if (q.auctionPrice() >= limitUp - TOUCH_TOLERANCE) {
                rows.add(stockRow(q.thscode(), q.name(), null, q.auctionPct(),
                        0, 0, "limit_up", "pending", null, null,
                        (int) Math.min(prev + 1, Integer.MAX_VALUE)));
            }
        }
        return rows;
    }

    /**
     * 断板 failed 行（官方池模式专属）：前日本地连板 &gt; 0 且今日既不在涨停池（真封）
     * 也不在炸板池（曾封开板）→ 晋级失败。status=failed、sealed_* 无口径 → null；
     * close/change_pct 无盘中源 → null 保留（不造行情时间/价格，§12.11）。
     */
    public static List<Map<String, Object>> failedRows(List<LimitUpPoolEntry> ups,
                                                       List<LimitBreakPoolEntry> breaks,
                                                       Map<String, Long> prevConsecUp,
                                                       Map<String, StrategyBar> bars) {
        Set<String> pooled = new HashSet<>();
        ups.forEach(e -> pooled.add(e.thscode()));
        breaks.forEach(e -> pooled.add(e.thscode()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Long> e : prevConsecUp.entrySet()) {
            if (e.getValue() <= 0 || pooled.contains(e.getKey())) {
                continue;
            }
            StrategyBar bar = bars.get(e.getKey());
            rows.add(stockRow(e.getKey(), null, fallbackClose(bar), fallbackPct(bar),
                    0, 0, "failed", null, null, isOneWord(bar),
                    (int) Math.min(e.getValue() + 1, Integer.MAX_VALUE)));
        }
        return rows;
    }

    /** 本地回退行（票07 行为 + status 字段）：官方缺失时如实标注，sealed_* 缺省 null。 */
    public static List<Map<String, Object>> localRows(Map<String, StrategyBar> bars, boolean down,
                                                      String status) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (StrategyBar bar : bars.values()) {
            long boards = down ? bar.consecutiveLimitDowns() : bar.consecutiveLimitUps();
            if (boards <= 0) {
                continue;
            }
            rows.add(stockRow(bar.symbol(), null, bar.close(), bar.changePct(),
                    bar.consecutiveLimitUps(), bar.consecutiveLimitDowns(),
                    status, null, null, isOneWord(bar), (int) boards));
        }
        return rows;
    }

    /**
     * 按 boards 降序分 tiers；层内 status 主状态→炸/翘→断/止排序，同级 symbol 升序
     * （TSP 排序语义 + symbol 决定化）。消费并移除行内 _boards。
     */
    public static List<Map<String, Object>> tiersOf(Collection<Map<String, Object>> rows,
                                                    String mainStatus, String brokenStatus) {
        Map<Integer, List<Map<String, Object>>> grouped = new TreeMap<>();
        for (Map<String, Object> row : rows) {
            int boards = ((Number) row.remove("_boards")).intValue();
            grouped.computeIfAbsent(boards, k -> new ArrayList<>()).add(row);
        }
        List<Map<String, Object>> tiers = new ArrayList<>();
        for (Map.Entry<Integer, List<Map<String, Object>>> e : grouped.entrySet()) {
            List<Map<String, Object>> stocks = e.getValue();
            stocks.sort(Comparator
                    .comparingInt((Map<String, Object> r) -> statusOrder(
                            (String) r.get("status"), mainStatus, brokenStatus))
                    .thenComparing(r -> (String) r.get("symbol")));
            Map<String, Object> tier = new LinkedHashMap<>();
            tier.put("boards", e.getKey());
            tier.put("count", stocks.size());
            tier.put("stocks", stocks);
            tiers.add(tier);
        }
        Collections.reverse(tiers);   // TreeMap 键升序 → 逆序出层（boards 降序）
        return tiers;
    }

    public static int statusOrder(String status, String main, String broken) {
        if (main.equals(status)) {
            return 0;
        }
        if (broken.equals(status)) {
            return 1;
        }
        return 2;
    }

    /** sealed_counts 形状（TSP _count_sealed 同形：未就绪/无口径 → 全 0 形，不出 null）。 */
    public static Map<String, Integer> sealedCounts(int real, int fake, int pending) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("real", real);
        counts.put("fake", fake);
        counts.put("pending", pending);
        return counts;
    }

    /** 从 tiers 行内 sealed_status 汇总（TSP 最终装配同源语义）。 */
    public static Map<String, Integer> sealedCountsFromTiers(List<Map<String, Object>> tiers) {
        int real = 0;
        int fake = 0;
        int pending = 0;
        for (Map<String, Object> tier : tiers) {
            for (Object s : (List<?>) tier.get("stocks")) {
                Object sealed = ((Map<?, ?>) s).get("sealed_status");
                if ("real".equals(sealed)) {
                    real++;
                } else if ("fake".equals(sealed)) {
                    fake++;
                } else if ("pending".equals(sealed)) {
                    pending++;
                }
            }
        }
        return sealedCounts(real, fake, pending);
    }

    /**
     * 连板晋级率行（M17-P2，[M25-P1] 补成员明细）：from=1..max，yesterday=昨日
     * 连板数==from 计数、today=今日连板数==from+1 计数、rate=today/yesterday 三位
     * 小数（yesterday=0 → null；连板定义保证今日 N+1 板 ⊆ 昨日 N 板，两映射同源自洽）。
     *
     * <p><b>层级上界取两侧最大值</b>（M25 修）：`max(昨日最高板, 今日最高板-1)`。
     * 原实现只看今日最高板-1——昨日 5 板股今日<b>全部断板</b>（今日最高仅首板）时
     * 返回空数组，「高位板集体断板」这一最关键的退潮信号被静默吞掉。今日无任何连板
     * （{@code todayConsec} 空）而昨日有 → 逐层 today=0 / rate=0.0，是「全断」事实
     * 而非缺数据；昨日侧空（无基准）才返回空数组。
     *
     * <p>行级新增 {@code promoted}/{@code broken}：该层昨日成员中今日晋级 N+1 板的
     * 名单、与未晋级的名单（symbol 升序，{@code name} 由调用方回填或经 nameOf 解析）。
     * 一个标的昨日 N 板今日再封板必为 N+1 板（严格连续口径），故今日无该 symbol
     * 即断板——不存在「今日 N 板」的中间态。
     *
     * @param prevConsec  前一交易日 symbol→连板数（仅 &gt;0 行）
     * @param todayConsec 今日 symbol→连板数（仅 &gt;1 行；from+1 侧只有连板有意义）
     */
    public static List<Map<String, Object>> promotionRows(Map<String, Long> prevConsec,
                                                          Map<String, Long> todayConsec) {
        return promotionRows(prevConsec, todayConsec, null);
    }

    /** 同上，{@code nameOf} 为空则 name 恒 null（调用方另行批量回填）。 */
    public static List<Map<String, Object>> promotionRows(Map<String, Long> prevConsec,
                                                          Map<String, Long> todayConsec,
                                                          java.util.function.Function<String, String> nameOf) {
        if (prevConsec.isEmpty()) {
            return List.of();   // 无昨日基准 → 晋级率无定义（不造 100% / 0%）
        }
        TreeMap<Integer, Integer> prevByBoards = new TreeMap<>();
        for (Long boards : prevConsec.values()) {
            prevByBoards.merge(boards.intValue(), 1, Integer::sum);
        }
        TreeMap<Integer, Integer> todayByBoards = new TreeMap<>();
        for (Long boards : todayConsec.values()) {
            todayByBoards.merge(boards.intValue(), 1, Integer::sum);
        }
        int maxFrom = Math.max(prevByBoards.lastKey(),
                todayByBoards.isEmpty() ? 0 : todayByBoards.lastKey() - 1);
        List<Map<String, Object>> out = new ArrayList<>();
        for (int from = 1; from <= maxFrom; from++) {
            int yesterday = prevByBoards.getOrDefault(from, 0);
            int today = todayByBoards.getOrDefault(from + 1, 0);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("from", from);
            row.put("yesterday", yesterday);
            row.put("today", today);
            row.put("rate", yesterday == 0 ? null
                    : Math.round(today * 1000.0 / yesterday) / 1000.0);
            row.put("promoted", levelMembers(prevConsec, todayConsec, from, true, nameOf));
            row.put("broken", levelMembers(prevConsec, todayConsec, from, false, nameOf));
            out.add(row);
        }
        return out;
    }

    /** 某层昨日成员按「今日是否晋级 N+1 板」切分（symbol 升序）。 */
    private static List<Map<String, Object>> levelMembers(Map<String, Long> prevConsec,
                                                          Map<String, Long> todayConsec,
                                                          int from, boolean promoted,
                                                          java.util.function.Function<String, String> nameOf) {
        List<String> symbols = new ArrayList<>();
        for (Map.Entry<String, Long> e : prevConsec.entrySet()) {
            if (e.getValue() != from) {
                continue;
            }
            Long now = todayConsec.get(e.getKey());
            boolean advanced = now != null && now == from + 1L;
            if (advanced == promoted) {
                symbols.add(e.getKey());
            }
        }
        Collections.sort(symbols);
        List<Map<String, Object>> out = new ArrayList<>(symbols.size());
        for (String symbol : symbols) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", symbol);
            m.put("name", nameOf == null ? null : nameOf.apply(symbol));
            out.add(m);
        }
        return out;
    }
}
