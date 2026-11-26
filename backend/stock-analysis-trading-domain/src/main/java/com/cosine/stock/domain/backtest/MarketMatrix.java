package com.cosine.stock.domain.backtest;

/**
 * 撮合输入矩阵（移植 TSP {@code MarketMatrix}：不可变 time × asset 列族）。
 *
 * <p>由「长表面板 + 布尔信号序列」经 {@link MarketMatrixBuilder} 单入口构建；
 * 全部数组按 {@code index = timeId × assetCount + assetId} 平铺，构建时已做防御性
 * 拷贝，调用方不得改写。价格/score 参考列在构建时经 float32 收敛（TSP numpy
 * float32 存储口径，取用时升位 double，保证与 Python 逐位一致）。
 *
 * <p>涨跌停锁标志（limitUp/DownLocked）与 tradable 由上游携带：本票 golden 的
 * 锁标志由 fixture 面板列直接提供（TSP 同为 panel 列 signal_limit_up/down 散射）、
 * tradable 按矩阵构建期派生（价格/量有效性，纯数组运算）——从涨跌停价现算锁标志
 * 属票 02（PriceLimits + instruments），不在本票范围。
 *
 * <p>分钟级字段不移植：entry_price 逐格覆盖与 minute_exit_trigger 参考
 * （spec out-of-scope）不在本类；referencePrice 列保留（ma5/ma10/ma20 参考列），
 * 供后续分钟面使用，本票引擎不消费。
 */
public final class MarketMatrix {

    private final int timeCount;
    private final int assetCount;
    private final String[] timestampLabels;
    private final String[] symbols;
    private final String[] names;
    private final double[] open;
    private final double[] high;
    private final double[] low;
    private final double[] close;
    private final double[] volume;
    private final double[] score;
    private final boolean[] entry;
    private final boolean[] exit;
    private final boolean[] tradable;
    private final boolean[] limitUpLocked;
    private final boolean[] limitDownLocked;
    private final double[] referencePrice;
    /** M150：逐格价格缩放（hfq 的 cum_t；qfq 为 null）。 */
    private final double[] scale;
    private final int[] entrySignalTime;
    private final int[] exitSignalTime;
    private final int[] entrySignalCode;
    private final int[] exitSignalCode;
    private final String[] entrySignalIds;
    private final String[] exitSignalIds;

    MarketMatrix(int timeCount, int assetCount, String[] timestampLabels, String[] symbols,
                 String[] names, double[] open, double[] high, double[] low, double[] close,
                 double[] volume, double[] score, boolean[] entry, boolean[] exit,
                 boolean[] tradable, boolean[] limitUpLocked, boolean[] limitDownLocked,
                 double[] referencePrice, double[] scale,
                 int[] entrySignalTime, int[] exitSignalTime,
                 int[] entrySignalCode, int[] exitSignalCode, String[] entrySignalIds,
                 String[] exitSignalIds) {
        this.timeCount = timeCount;
        this.assetCount = assetCount;
        this.timestampLabels = timestampLabels;
        this.symbols = symbols;
        this.names = names;
        this.open = open;
        this.high = high;
        this.low = low;
        this.close = close;
        this.volume = volume;
        this.score = score;
        this.entry = entry;
        this.exit = exit;
        this.tradable = tradable;
        this.limitUpLocked = limitUpLocked;
        this.limitDownLocked = limitDownLocked;
        this.referencePrice = referencePrice;
        this.scale = scale;
        this.entrySignalTime = entrySignalTime;
        this.exitSignalTime = exitSignalTime;
        this.entrySignalCode = entrySignalCode;
        this.exitSignalCode = exitSignalCode;
        this.entrySignalIds = entrySignalIds;
        this.exitSignalIds = exitSignalIds;
    }

    public int timeCount() {
        return timeCount;
    }

    public int assetCount() {
        return assetCount;
    }

    /** 形状 [timeCount, assetCount]（TSP matrix.shape 投影）。 */
    public int[] shape() {
        return new int[] {timeCount, assetCount};
    }

    public String timestampLabel(int timeId) {
        return timestampLabels[timeId];
    }

    public String symbol(int assetId) {
        return symbols[assetId];
    }

    public String name(int assetId) {
        return names[assetId];
    }

    public double open(int timeId, int assetId) {
        return open[timeId * assetCount + assetId];
    }

    public double high(int timeId, int assetId) {
        return high[timeId * assetCount + assetId];
    }

    public double low(int timeId, int assetId) {
        return low[timeId * assetCount + assetId];
    }

    public double close(int timeId, int assetId) {
        return close[timeId * assetCount + assetId];
    }

    public double volume(int timeId, int assetId) {
        return volume[timeId * assetCount + assetId];
    }

    public double score(int timeId, int assetId) {
        return score[timeId * assetCount + assetId];
    }

    public boolean entry(int timeId, int assetId) {
        return entry[timeId * assetCount + assetId];
    }

    public boolean exit(int timeId, int assetId) {
        return exit[timeId * assetCount + assetId];
    }

    public boolean tradable(int timeId, int assetId) {
        return tradable[timeId * assetCount + assetId];
    }

    public boolean limitUpLocked(int timeId, int assetId) {
        return limitUpLocked[timeId * assetCount + assetId];
    }

    public boolean limitDownLocked(int timeId, int assetId) {
        return limitDownLocked[timeId * assetCount + assetId];
    }

    /**
     * M150 价格缩放（hfq 的 cum_t；qfq 恒 1.0）：交易所口径价 = 面板价 ÷ scale。
     * 无缩放列时恒 1.0（消费方据 {@link #hfq()} 决定是否走缩放分支）。
     */
    public double scaleAt(int timeId, int assetId) {
        if (scale == null) {
            return 1.0;
        }
        double value = scale[timeId * assetCount + assetId];
        return Double.isFinite(value) && value > 0 ? value : 1.0;
    }

    /** true = 面板携带缩放列（后复权口径）。 */
    public boolean hfq() {
        return scale != null;
    }

    public double referencePrice(int timeId, int assetId) {
        return referencePrice[timeId * assetCount + assetId];
    }

    /** 信号源时间（延迟前的信号行；-1 = 该格无信号）。 */
    public int entrySignalTime(int timeId, int assetId) {
        return entrySignalTime[timeId * assetCount + assetId];
    }

    public int exitSignalTime(int timeId, int assetId) {
        return exitSignalTime[timeId * assetCount + assetId];
    }

    /** 信号列编码（entry/exit_signal_ids 下标；-1 = 无）。 */
    public int entrySignalCode(int timeId, int assetId) {
        return entrySignalCode[timeId * assetCount + assetId];
    }

    public int exitSignalCode(int timeId, int assetId) {
        return exitSignalCode[timeId * assetCount + assetId];
    }

    public String entrySignalId(int code) {
        return code >= 0 && code < entrySignalIds.length ? entrySignalIds[code] : null;
    }

    public String exitSignalId(int code) {
        return code >= 0 && code < exitSignalIds.length ? exitSignalIds[code] : null;
    }

    /** 矩阵格是否有行情（任一 OHLC 有限；延迟右移与 independent 未来可交易日扫描共用）。 */
    public boolean present(int timeId, int assetId) {
        int idx = timeId * assetCount + assetId;
        return Double.isFinite(open[idx]) || Double.isFinite(high[idx])
                || Double.isFinite(low[idx]) || Double.isFinite(close[idx]);
    }

    /** 矩阵入场标志总数（TSP matrix.entry.sum()，buy_no_next_bar 计数用）。 */
    public long entryCount() {
        long count = 0;
        for (boolean flag : entry) {
            if (flag) {
                count++;
            }
        }
        return count;
    }

    public boolean hasAnyEntry() {
        for (boolean flag : entry) {
            if (flag) {
                return true;
            }
        }
        return false;
    }
}
