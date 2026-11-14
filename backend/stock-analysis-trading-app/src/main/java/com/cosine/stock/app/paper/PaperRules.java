package com.cosine.stock.app.paper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/**
 * 模拟盘纯域规则（票02；对偶上游 strategy/paper.py 纯函数面，逐字复刻）：
 * 费用三件套（滑点不利方向 / 最低佣金 5 元 / 印花税仅卖出）、板别涨跌停
 * （创业板/科创板 20% / 北交所 30% / 其余 10% / ETF 10%）、百股整手、
 * T+1 可卖批次现算、结算价印时间闸（无前视成交）。
 *
 * <p>舍入口径：Python {@code round()} 是银行家舍入——Java 侧统一
 * {@link RoundingMode#HALF_EVEN} 逐字对齐（边界 .xx5 行为一致，javadoc
 * 引用行号见各方法）。ST 未识别（无名称数据面，上游 paper.py:308 同注）。
 */
public final class PaperRules {

    public static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    /** 上游 paper.py:52-64 常量。 */
    public static final double DEFAULT_COMMISSION_PCT = 0.00025;
    public static final double MIN_COMMISSION = 5.0;
    public static final double DEFAULT_STAMP_TAX_PCT = 0.001;
    public static final double DEFAULT_SLIPPAGE_BPS = 5.0;
    public static final int MAX_POSTPONE_DAYS = 3;
    /** 结算价印时刻（北京墙钟）：开盘 09:30 / 收盘 15:00（paper.py:58-61）。 */
    public static final LocalTime SESSION_OPEN = LocalTime.of(9, 30);
    public static final LocalTime SESSION_CLOSE = LocalTime.of(15, 0);
    public static final int LOT_SIZE = 100;
    public static final int MAX_POSITION_SYMBOLS = 50;

    private PaperRules() {
    }

    // ── 舍入（Python round() = HALF_EVEN） ──

    /**
     * Python {@code round()} 的 Java 同构：对 double 的<b>精确二进制展开</b>
     * 做 HALF_EVEN 舍入。必须用 {@code new BigDecimal(value)}（精确构造）——
     * {@code valueOf} 会先经 Double.toString 最短表示（2.675 → 十进制恰好
     * 2.675），而 Python/C 圆整的是实际二进制值（2.675 的 double 是
     * 2.674999…，Python round(2.675,2)=2.67；round(2.685,2)=2.69 因其二进制
     * 展开略高于半点）。
     */
    public static double round(double value, int digits) {
        return new BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN).doubleValue();
    }

    // ── 费用（paper.py:292-303） ──

    /** 买入向上滑、卖出向下滑（对成交价不利方向）；round4、下限 0.01。 */
    public static double applySlippage(double price, String side, double slippageBps) {
        double adj = "buy".equals(side)
                ? price * (1 + slippageBps / 10000.0)
                : price * (1 - slippageBps / 10000.0);
        return round(Math.max(adj, 0.01), 4);
    }

    public static double buyFee(int qty, double price, double commissionPct) {
        return round(Math.max(qty * price * commissionPct, MIN_COMMISSION), 2);
    }

    public static double sellFee(int qty, double price, double commissionPct, double stampTaxPct) {
        return round(Math.max(qty * price * commissionPct, MIN_COMMISSION) + qty * price * stampTaxPct, 2);
    }

    // ── 涨跌停（paper.py:307-326） ──

    /** 板别幅度：创业板 300/301/302 与科创板 688/689 → 20%；北交所 43/83/87/92 → 30%；其余 10%；ETF 10%。 */
    public static double limitPct(String symbol, String assetType) {
        if ("etf".equals(assetType)) {
            return 0.10;
        }
        String code = symbol.split("\\.")[0];
        if (startsWithAny(code, "300", "301", "302", "688", "689")) {
            return 0.20;
        }
        if (startsWithAny(code, "43", "83", "87", "92")) {
            return 0.30;
        }
        return 0.10;
    }

    /** record（涨停价, 跌停价）；股票 2 位、ETF 3 位小数。 */
    public record LimitPrices(double up, double down) { }

    public static LimitPrices limitPrices(double prevClose, String symbol, String assetType) {
        double pct = limitPct(symbol, assetType);
        int digits = "etf".equals(assetType) ? 3 : 2;
        return new LimitPrices(round(prevClose * (1 + pct), digits), round(prevClose * (1 - pct), digits));
    }

    // ── 资产类别 / 数量（paper.py:330-339, 400-401） ──

    /** 前缀 51/56/58/15 且 .SH/.SZ 结尾 → etf，其余 stock（上游 create_order 内联解析同款）。 */
    public static String assetTypeOf(String symbol) {
        String code = symbol.split("\\.")[0];
        boolean suffix = symbol.endsWith(".SH") || symbol.endsWith(".SZ");
        return suffix && startsWithAny(code, "51", "56", "58", "15") ? "etf" : "stock";
    }

    /** 下取整到百股整数倍。 */
    public static int normalizeQty(int qty) {
        return (qty / LOT_SIZE) * LOT_SIZE;
    }

    /** 按金额估算数量：金额/参考价 向下取整到百股（未计费用）；参考价 ≤0 → 0。 */
    public static int qtyFromAmount(double amount, double refPrice) {
        if (refPrice <= 0) {
            return 0;
        }
        return normalizeQty((int) (amount / refPrice));
    }

    // ── T+1 可卖（paper.py:599-603） ──

    /**
     * T+1 可卖数量：buy_date &lt; today 的批次之和；today 为 null → 全部可卖
     * （重建口径）。ISO 日期字典序即日期序；qty 可能为 corp_action 后的小数
     * （round6），求和后取 int（上游同口径）。
     */
    @SuppressWarnings("unchecked")
    public static int availableOf(Map<String, Object> position, String today) {
        if (position == null) {
            return 0;
        }
        Object lotsRaw = position.get("lots");
        if (!(lotsRaw instanceof List<?> lots)) {
            return 0;
        }
        double sum = 0;
        for (Object o : lots) {
            if (!(o instanceof Map<?, ?> lot)) {
                continue;
            }
            String lotDate = String.valueOf(lot.get("date"));
            double lotQty = lot.get("qty") instanceof Number n ? n.doubleValue() : 0;
            if (today == null || lotDate.compareTo(today) < 0) {
                sum += lotQty;
            }
        }
        return (int) sum;
    }

    // ── 结算价印时间闸（paper.py:929-947） ──

    /**
     * 订单（盘中排队的按排队时刻）是否晚于 day 结算价打印时刻：
     * next_open 比 09:30、close/market 比 15:00（北京墙钟，同日 &ge; 阈值）。
     * 时间戳缺失/无法解析 → false（沿用原行为不拦截）；非当日 → false。
     */
    public static boolean placedAfterPriceTime(Map<String, Object> order, String day) {
        String stamp = order.get("queued_at") != null
                ? String.valueOf(order.get("queued_at"))
                : order.get("created_at") != null ? String.valueOf(order.get("created_at")) : null;
        if (stamp == null) {
            return false;
        }
        OffsetDateTime ts;
        try {
            ts = OffsetDateTime.parse(stamp);
        } catch (DateTimeParseException e) {
            return false;
        }
        OffsetDateTime beijing = ts.toInstant().atZone(BEIJING).toOffsetDateTime();
        if (!beijing.toLocalDate().toString().equals(day)) {
            return false;
        }
        LocalTime priceTime = "next_open".equals(order.get("order_type")) ? SESSION_OPEN : SESSION_CLOSE;
        return !beijing.toLocalTime().isBefore(priceTime);
    }

    /** 北京当日 ISO（cn_today 对偶）。 */
    public static String cnToday() {
        return LocalDate.now(BEIJING).toString();
    }

    /** 北京当前 ISO 时间戳（cn_now().isoformat() 对偶）。 */
    public static String cnNowIso() {
        return OffsetDateTime.now(BEIJING).toString();
    }

    private static boolean startsWithAny(String code, String... prefixes) {
        for (String p : prefixes) {
            if (code.startsWith(p)) {
                return true;
            }
        }
        return false;
    }
}
