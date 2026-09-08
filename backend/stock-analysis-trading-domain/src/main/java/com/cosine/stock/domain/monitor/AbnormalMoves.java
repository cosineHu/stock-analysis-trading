package com.cosine.stock.domain.monitor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 异动检测领域纯函数（票 M3-06）——移植 TSP app/services/abnormal_moves.py 的
 * 交易所异动规则口径（port-trace 同票登记）：
 *
 * <ul>
 *   <li><b>板块规则表</b>（{@link #thresholdsFor}）：主板 3日±20%、10日 +100%/−50%、
 *       30日 +200%/−70%；创业板/科创板 3日±30%；北交所 3日±40%（10/30日各板块一致
 *       且负向更严——TSP _MAIN/_GEM_STAR/_BSE 逐值镜像）；「N日内 M 次同向异常波动」
 *       需事件计数，TSP 亦未实现，声明不做；</li>
 *   <li><b>窗口偏离与接近度</b>（{@link #windowStat}）：窗口 3d/10d/30d，value =
 *       N 日累计涨跌幅（本仓近似口径：无基准指数扣减——指数日频数据面未接线，
 *       TSP deviate_Nd = 个股动量 − 指数动量，本仓以裸动量近似并如实声明）；
 *       threshold 按偏离方向取表（live ≥ 0 用正向阈值、&lt; 0 用负向）；
 *       <b>closeness = |live| / threshold</b>（≥1 已触发、≥0.7 边缘、其余观察，
 *       {@link #statusOf}）；</li>
 *   <li><b>六类标签</b>（{@link #detectLabels}，INTEGRATION-PLAN §10.10 fuyao
 *       异动原因同名词表）：LIMIT_UP/LIMIT_DOWN 基于 enriched 日频（涨跌停锁板，
 *       连板计数 &gt; 0）；SHARP_RISE/SHARP_FALL = 盘中快照序列窗口（默认 30 分钟）
 *       首尾价格变化幅度 ≥ sharpPct（急涨/急跌——幅度口径）；
 *       RAPID_RALLY/RAPID_DECLINE = 盘中相邻快照（跨度 ≤ rapidSpanMs）涨跌幅
 *       ≥ rapidPct（快速拉升/快速回落——速度口径）。标签阈值由调用方传入
 *       （引擎用默认常量），六类词表本身为 fuyao 官方词汇、判定口径为本仓定义
 *       （TSP abnormal_moves 无六类标签面，声明）。</li>
 * </ul>
 *
 * <p>NaN≡null：输入价格不可用（NaN/≤0）→ 对应窗口/标签不产出（不补零不臆造）。
 * 不知道：HTTP、存储、评估引擎（引擎为 app 层编排）。
 */
public final class AbnormalMoves {

    /** 异动规则窗口键（TSP DEVIATION_WINDOWS + abnormal 规则 abnormal_window 词表）。 */
    public static final List<String> WINDOWS = List.of("3d", "10d", "30d");

    /** 六类标签词表（INTEGRATION-PLAN §10.10 fuyao 异动原因词汇，定义序）。 */
    public static final String LIMIT_UP = "LIMIT_UP";
    public static final String LIMIT_DOWN = "LIMIT_DOWN";
    public static final String SHARP_RISE = "SHARP_RISE";
    public static final String SHARP_FALL = "SHARP_FALL";
    public static final String RAPID_RALLY = "RAPID_RALLY";
    public static final String RAPID_DECLINE = "RAPID_DECLINE";

    /** 状态词汇（TSP _status_of 镜像）：closeness ≥1 已触发 / ≥0.7 边缘 / 观察。 */
    public static final String STATUS_TRIGGERED = "triggered";
    public static final String STATUS_EDGE = "edge";
    public static final String STATUS_WATCH = "watch";

    /** 各板块 × 窗口阈值（小数）：{窗口天数: [正向, 负向]}（TSP 逐值镜像）。 */
    private static final double[][] MAIN = {{0.20, 0.20}, {1.00, 0.50}, {2.00, 0.70}};
    private static final double[][] GEM_STAR = {{0.30, 0.30}, {1.00, 0.50}, {2.00, 0.70}};
    private static final double[][] BSE = {{0.40, 0.40}, {1.00, 0.50}, {2.00, 0.70}};

    /** 盘中急涨急跌窗口默认跨度（快照序列回看窗，毫秒）：30 分钟。 */
    public static final long DEFAULT_INTRADAY_WINDOW_MS = 30L * 60_000L;
    /** 盘中快速拉升/回落默认跨度上限（相邻快照最大间隔，毫秒）：5 分钟。 */
    public static final long DEFAULT_RAPID_SPAN_MS = 5L * 60_000L;

    private AbnormalMoves() {
    }

    // ─────────────────────────────────────────────── 板块规则表

    /** 北交所代码前缀（TSP {"43","83","87","92"} 显式集——不用 contains 防误配）。 */
    private static final Set<String> BSE_PREFIXES = Set.of("43", "83", "87", "92");

    /** 按代码前缀判定板块（TSP board_of 镜像；thscode 规范形）。 */
    public static String boardOf(String symbol) {
        String code = codeOf(symbol);
        if (symbol != null && symbol.endsWith(".BJ")
                || code.length() >= 2 && BSE_PREFIXES.contains(code.substring(0, 2))) {
            return "北交所";
        }
        if (code.startsWith("68")) {
            return "科创板";
        }
        if (code.startsWith("30")) {
            return "创业板";
        }
        return "主板";
    }

    /** 风险警示名称判定（TSP is_st_name 镜像：名称含 ST，大小写不敏感）。 */
    public static boolean isStName(String name) {
        return name != null && name.toUpperCase().contains("ST");
    }

    /** 板块规则阈值表（浅拷贝防调用方污染；序 = WINDOWS 定义序 3d/10d/30d）。 */
    public static double[][] thresholdsFor(String symbol) {
        String board = boardOf(symbol);
        double[][] table = switch (board) {
            case "北交所" -> BSE;
            case "创业板", "科创板" -> GEM_STAR;
            default -> MAIN;
        };
        double[][] copy = new double[table.length][];
        for (int i = 0; i < table.length; i++) {
            copy[i] = table[i].clone();
        }
        return copy;
    }

    // ─────────────────────────────────────────────── 窗口偏离与接近度

    /**
     * 单窗口异动统计：value = N 日累计涨跌幅（输入 NaN/价格非法 → null 统计——
     * 不产出该窗口）；threshold 按偏离方向取板块表（live ≥ 0 正向、否则负向）；
     * closeness = |live| / threshold（threshold ≤ 0 → 0.0，防御性）。
     */
    public static WindowStat windowStat(String windowKey, Double liveDeviation,
                                        double upThreshold, double downThreshold) {
        if (liveDeviation == null || Double.isNaN(liveDeviation) || !Double.isFinite(liveDeviation)) {
            return null;
        }
        double threshold = liveDeviation >= 0 ? upThreshold : downThreshold;
        double closeness = threshold > 0 ? Math.abs(liveDeviation) / threshold : 0.0;
        return new WindowStat(windowKey, liveDeviation, threshold, closeness);
    }

    /** N 日累计涨跌幅：latest/priorN − 1（prior 非法 → NaN，fail-closed）。 */
    public static double momentum(double latestClose, double priorClose) {
        if (!Double.isFinite(latestClose) || !Double.isFinite(priorClose)
                || latestClose <= 0 || priorClose <= 0) {
            return Double.NaN;
        }
        return latestClose / priorClose - 1;
    }

    /** 接近度 → 状态（TSP _status_of 镜像）。 */
    public static String statusOf(double closeness) {
        if (closeness >= 1.0) {
            return STATUS_TRIGGERED;
        }
        if (closeness >= 0.7) {
            return STATUS_EDGE;
        }
        return STATUS_WATCH;
    }

    /**
     * 日频窗口族：closes = 升序有效收盘序列（最后一项为最新），windows 第 i 项对应
     * WINDOWS[i] 的天数（3/10/30）。缺历史（close 数 ≤ N）→ 该窗口 null（不产出）。
     */
    public static Map<String, WindowStat> dailyWindows(double[] closesAsc, String symbol) {
        double[][] thresholds = thresholdsFor(symbol);
        Map<String, WindowStat> out = new LinkedHashMap<>();
        for (int i = 0; i < WINDOWS.size(); i++) {
            int days = Integer.parseInt(WINDOWS.get(i).replace("d", ""));
            if (closesAsc == null || closesAsc.length <= days) {
                continue;
            }
            double live = momentum(closesAsc[closesAsc.length - 1], closesAsc[closesAsc.length - 1 - days]);
            WindowStat stat = windowStat(WINDOWS.get(i), Double.isNaN(live) ? null : live,
                    thresholds[i][0], thresholds[i][1]);
            if (stat != null) {
                out.put(WINDOWS.get(i), stat);
            }
        }
        return out;
    }

    // ─────────────────────────────────────────────── 六类标签

    /**
     * 盘中快照序列形态（急涨急跌幅度 + 快速拉升回落速度，本仓定义口径）。
     *
     * @param sharpRise    窗口首尾涨幅 ≥ sharpPct（急涨）
     * @param sharpFall    窗口首尾跌幅 ≤ −sharpPct（急跌）
     * @param rapidRally   存在相邻快照对（跨度 ≤ rapidSpanMs）涨幅 ≥ rapidPct（快速拉升）
     * @param rapidDecline 存在相邻快照对（跨度 ≤ rapidSpanMs）跌幅 ≤ −rapidPct（快速回落）
     */
    public record IntradayShape(boolean sharpRise, boolean sharpFall,
                                boolean rapidRally, boolean rapidDecline) {
    }

    /**
     * 盘中形态判定：series = 引擎轮询节拍的 (ts, price) 升序采样。窗口 =
     * series 尾点 − intradayWindowMs（首样本缺窗口时以现存样本近似——序列冷启动
     * 按实际可得窗口判定，声明）；价格非法（NaN/≤0）样本跳过；样本 &lt; 2 → 全 false。
     */
    public static IntradayShape intradayShape(List<PriceSample> series, long intradayWindowMs,
                                              long rapidSpanMs, double sharpPct, double rapidPct) {
        if (series == null || series.size() < 2) {
            return new IntradayShape(false, false, false, false);
        }
        List<PriceSample> valid = new ArrayList<>(series.size());
        for (PriceSample s : series) {
            if (s != null && Double.isFinite(s.price()) && s.price() > 0) {
                valid.add(s);
            }
        }
        if (valid.size() < 2) {
            return new IntradayShape(false, false, false, false);
        }
        long cutoff = valid.getLast().tsMs() - intradayWindowMs;
        int start = 0;
        while (start < valid.size() - 1 && valid.get(start).tsMs() < cutoff) {
            start++;
        }
        PriceSample first = valid.get(start);
        PriceSample last = valid.getLast();
        double windowChange = last.price() / first.price() - 1;
        boolean sharpRise = windowChange >= sharpPct;
        boolean sharpFall = windowChange <= -sharpPct;

        boolean rapidRally = false;
        boolean rapidDecline = false;
        for (int i = 1; i < valid.size(); i++) {
            PriceSample prev = valid.get(i - 1);
            PriceSample cur = valid.get(i);
            long span = cur.tsMs() - prev.tsMs();
            if (span <= 0 || span > rapidSpanMs) {
                continue;
            }
            double step = cur.price() / prev.price() - 1;
            if (step >= rapidPct) {
                rapidRally = true;
            }
            if (step <= -rapidPct) {
                rapidDecline = true;
            }
        }
        return new IntradayShape(sharpRise, sharpFall, rapidRally, rapidDecline);
    }

    /** 盘中价格采样（引擎轮询节拍的快照序列元素）。 */
    public record PriceSample(long tsMs, double price) {
    }

    /**
     * 六类标签判定（定义序 = 词表序）：LIMIT_UP/LIMIT_DOWN 来自 enriched 日频
     * 涨跌停锁板（连板计数 &gt; 0）；其余来自 {@link IntradayShape}。
     */
    public static List<String> detectLabels(boolean limitUpLocked, boolean limitDownLocked,
                                            IntradayShape shape) {
        List<String> labels = new ArrayList<>(6);
        if (limitUpLocked) {
            labels.add(LIMIT_UP);
        }
        if (limitDownLocked) {
            labels.add(LIMIT_DOWN);
        }
        if (shape != null) {
            if (shape.sharpRise()) {
                labels.add(SHARP_RISE);
            }
            if (shape.sharpFall()) {
                labels.add(SHARP_FALL);
            }
            if (shape.rapidRally()) {
                labels.add(RAPID_RALLY);
            }
            if (shape.rapidDecline()) {
                labels.add(RAPID_DECLINE);
            }
        }
        return List.copyOf(labels);
    }

    // ─────────────────────────────────────────────── 辅助

    private static String codeOf(String symbol) {
        if (symbol == null || symbol.isEmpty()) {
            return "";
        }
        int dot = symbol.indexOf('.');
        return dot >= 0 ? symbol.substring(0, dot) : symbol;
    }

    /** 单窗口异动统计（TSP build_overview windows 元素同构：value/threshold/closeness）。 */
    public record WindowStat(String window, double value, double threshold, double closeness) {
    }
}
