package com.cosine.stock.domain.backtest;

/**
 * 撮合配置（移植 TSP engine.py {@code MatcherConfig} dataclass，字段/默认值一一对应）。
 *
 * <p>成交口径（CONTEXT.md T+1 成交口径）：{@code close_t}=信号当日收盘、
 * {@code open_t+1}=信号右移一日次日开盘；matching 为向后兼容入口——仅传 matching 时
 * entry/exit 都取同值，显式传 entryFill/exitFill 时以二者为准（允许建仓/清仓口径不同）。
 *
 * <p>费用口径：买入腿 = 佣金 + 滑点；卖出腿 = 佣金 + 印花税 + 滑点；
 * commission 未显式给出时回退 fees_pct 作为双边佣金（无印花税，向后兼容）；
 * 滑点默认 5bps。
 *
 * <p>分钟级精确成交（TSP minute_fill / {@code exit_fill="signal_next_minute"}）：
 * {@code minuteFill=true} 时引擎按当日分钟K细化成交价（穿越参考线 / VWAP 退化），
 * {@code SIGNAL_NEXT_MINUTE} 出场口径按分钟收盘穿越后的<b>下一分钟开盘</b>成交
 * （引擎侧消费 {@code MinuteFillLoader} 注入的分钟K——本类只建模口径开关，
 * 数据面属引擎编排）。
 */
public record MatcherConfig(
        FillPolicy matching,
        FillPolicy entryFill,
        FillPolicy exitFill,
        double feesPct,
        Double commissionPct,
        Double stampTaxPct,
        double slippageBps,
        Double stopLossPct,
        Double takeProfitPct,
        Double trailingStopPct,
        Double trailingTakeProfitActivatePct,
        Double trailingTakeProfitDrawdownPct,
        Integer maxHoldDays,
        int maxPositions,
        double maxExposurePct,
        Double scoreMin,
        Double scoreMax,
        double initialCapital,
        PositionSizing positionSizing,
        boolean minuteFill,
        PositionPolicyContract.ComputeFn positionPolicyCompute,
        java.util.Map<String, Object> positionPolicyParams) {

    /** 成交口径（TSP Literal["close_t", "open_t", "open_t+1", "signal_next_minute"]；
     * open_t 仅限入场，signal_next_minute 仅限出场）。 */
    public enum FillPolicy {
        /** 信号当日收盘成交。 */
        CLOSE_T,
        /** 信号当日开盘成交（上游 2f27d5394：竞价/开盘前信号专用——9:25 定型、
         * 开盘前下单，当日开盘价才是真实可成交价；不延后信号、一字板由
         * onePriceLimit 拦截）。 */
        OPEN_T,
        /** 信号右移一日、次日开盘成交。 */
        OPEN_T_PLUS_1,
        /** 分钟触发出场：分钟收盘向下穿越触发线 → 下一分钟开盘成交（仅 exitFill 合法）。 */
        SIGNAL_NEXT_MINUTE
    }

    /** 仓位分配（TSP Literal["equal", "score_weight"]）。 */
    public enum PositionSizing {
        /** 等权：当日入选候选均分预算。 */
        EQUAL,
        /** 按 score 归一化加权（score ≤ 0 的候选权重取 0，全 0 时回退等权）。 */
        SCORE_WEIGHT,
        /** 策略化仓位（M152）：compute 按当日 ctx 给候选权重 + 预算缩放；compute
         * 缺席/抛错/输出非法当日回退等权（position_policy_fallback 计数）。 */
        POLICY
    }

    /** TSP dataclass 同款默认值。 */
    public static MatcherConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 佣金生效值：显式 commission_pct 优先，否则回退 fees_pct（双边佣金）。 */
    public double commissionPctResolved() {
        return commissionPct != null ? commissionPct : feesPct;
    }

    /**
     * _refines_daily_fill（上游 simulator.py:133-136，b832a9dac 信号时序门）：
     * 全日分钟行情只能细化<b>前一交易日已知</b>的信号（open_t+1 次日执行侧）——
     * close_t 收盘确认的信号保留日K价（同日分钟价对收盘确认信号是<b>前视</b>：
     * 15:00 才知道信号，9:31 的价填不进去）；open_t 竞价口径同理不细化（开盘
     * 定价成交）。显式分钟触发（exit_fill=signal_next_minute）另行处理，不经此门。
     */
    public boolean refinesDailyFill(String side) {
        FillPolicy timing = "buy".equals(side) ? entryFill : exitFill;
        return minuteFill && timing == FillPolicy.OPEN_T_PLUS_1;
    }

    /** 买入腿成本：佣金 + 滑点。 */
    public double buyCostPct() {
        return commissionPctResolved() + slippageBps / 10000.0;
    }

    /** 卖出腿成本：佣金 + 印花税（未设为 0）+ 滑点。 */
    public double sellCostPct() {
        return commissionPctResolved() + (stampTaxPct != null ? stampTaxPct : 0.0) + slippageBps / 10000.0;
    }

    /** 可变参构建器：未给字段取 TSP dataclass 默认；entryFill/exitFill 未给时回退 matching。 */
    public static final class Builder {
        private FillPolicy matching = FillPolicy.CLOSE_T;
        private FillPolicy entryFill;
        private FillPolicy exitFill;
        private double feesPct = 0.0002;
        private Double commissionPct;
        private Double stampTaxPct;
        private double slippageBps = 5.0;
        private Double stopLossPct;
        private Double takeProfitPct;
        private Double trailingStopPct;
        private Double trailingTakeProfitActivatePct;
        private Double trailingTakeProfitDrawdownPct;
        private Integer maxHoldDays;
        private int maxPositions = 10;
        private double maxExposurePct = 1.0;
        private Double scoreMin;
        private Double scoreMax;
        private double initialCapital = 1_000_000.0;
        private PositionSizing positionSizing = PositionSizing.EQUAL;
        private boolean minuteFill;
        private PositionPolicyContract.ComputeFn positionPolicyCompute;
        private java.util.Map<String, Object> positionPolicyParams;

        private Builder() {
        }

        /** 向后兼容入口：同时设定 entry/exit 口径。 */
        public Builder matching(FillPolicy matching) {
            this.matching = matching;
            return this;
        }

        public Builder entryFill(FillPolicy entryFill) {
            this.entryFill = entryFill;
            return this;
        }

        public Builder exitFill(FillPolicy exitFill) {
            this.exitFill = exitFill;
            return this;
        }

        public Builder feesPct(double feesPct) {
            this.feesPct = feesPct;
            return this;
        }

        public Builder commissionPct(Double commissionPct) {
            this.commissionPct = commissionPct;
            return this;
        }

        public Builder stampTaxPct(Double stampTaxPct) {
            this.stampTaxPct = stampTaxPct;
            return this;
        }

        public Builder slippageBps(double slippageBps) {
            this.slippageBps = slippageBps;
            return this;
        }

        public Builder stopLossPct(Double stopLossPct) {
            this.stopLossPct = stopLossPct;
            return this;
        }

        public Builder takeProfitPct(Double takeProfitPct) {
            this.takeProfitPct = takeProfitPct;
            return this;
        }

        public Builder trailingStopPct(Double trailingStopPct) {
            this.trailingStopPct = trailingStopPct;
            return this;
        }

        public Builder trailingTakeProfit(Double activatePct, Double drawdownPct) {
            this.trailingTakeProfitActivatePct = activatePct;
            this.trailingTakeProfitDrawdownPct = drawdownPct;
            return this;
        }

        public Builder maxHoldDays(Integer maxHoldDays) {
            this.maxHoldDays = maxHoldDays;
            return this;
        }

        public Builder maxPositions(int maxPositions) {
            this.maxPositions = maxPositions;
            return this;
        }

        public Builder maxExposurePct(double maxExposurePct) {
            this.maxExposurePct = maxExposurePct;
            return this;
        }

        public Builder scoreMin(Double scoreMin) {
            this.scoreMin = scoreMin;
            return this;
        }

        public Builder scoreMax(Double scoreMax) {
            this.scoreMax = scoreMax;
            return this;
        }

        public Builder initialCapital(double initialCapital) {
            this.initialCapital = initialCapital;
            return this;
        }

        /** 策略化仓位注入（M152）：compute + params（上游 position_policy_compute/_params 同位）。 */
        public Builder positionPolicyCompute(PositionPolicyContract.ComputeFn compute) {
            this.positionPolicyCompute = compute;
            return this;
        }

        public Builder positionPolicyParams(java.util.Map<String, Object> params) {
            this.positionPolicyParams = params;
            return this;
        }

        public Builder positionSizing(PositionSizing positionSizing) {
            this.positionSizing = positionSizing;
            return this;
        }

        /** 分钟级精确成交开关（TSP minute_fill；引擎按注入的分钟K细化成交价）。 */
        public Builder minuteFill(boolean minuteFill) {
            this.minuteFill = minuteFill;
            return this;
        }

        public MatcherConfig build() {
            // 移动止盈「回撤 > 激活涨幅」显式报错（TSP strategy.py L1395-1407 同款）：
            // 旧实现静默钳制会把用户填的回撤改写成激活值，配置不生效却无提示
            if (trailingTakeProfitActivatePct != null && trailingTakeProfitDrawdownPct != null
                    && trailingTakeProfitDrawdownPct > trailingTakeProfitActivatePct) {
                throw new IllegalArgumentException(String.format(
                        "移动止盈回撤(%.0f%%)不能大于激活涨幅(%.0f%%), 请调整后再试",
                        trailingTakeProfitDrawdownPct * 100, trailingTakeProfitActivatePct * 100));
            }
            // signal_next_minute 仅限出场口径（TSP Literal：matching/entry_fill 只收
            // close_t/open_t+1）；fallback 到 matching 时 matching 不会取该值
            if (matching == FillPolicy.SIGNAL_NEXT_MINUTE
                    || entryFill == FillPolicy.SIGNAL_NEXT_MINUTE) {
                throw new IllegalArgumentException(
                        "signal_next_minute is only valid as exit_fill");
            }
            FillPolicy entry = entryFill != null ? entryFill : matching;
            FillPolicy exit = exitFill != null ? exitFill : matching;
            return new MatcherConfig(matching, entry, exit, feesPct, commissionPct, stampTaxPct,
                    slippageBps, stopLossPct, takeProfitPct, trailingStopPct,
                    trailingTakeProfitActivatePct, trailingTakeProfitDrawdownPct,
                    maxHoldDays, maxPositions, maxExposurePct, scoreMin, scoreMax,
                    initialCapital, positionSizing, minuteFill,
                    positionPolicyCompute, positionPolicyParams);
        }
    }
}
