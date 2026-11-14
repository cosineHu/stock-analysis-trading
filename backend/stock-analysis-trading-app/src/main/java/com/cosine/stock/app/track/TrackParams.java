package com.cosine.stock.app.track;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.TrackErrors;
import com.cosine.stock.domain.backtest.MatcherConfig;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 注册跟踪参数快照（票 M4-09）：track_registrations.params jsonb 的 Java 形态 +
 * fail-closed 解析/校验（创建与回调执行共用同一条解析路径——落库快照在执行时
 * 重放校验，schema 演进或快照损坏在运行期暴露而非静默变口径）。
 *
 * <p>快照形状（jsonb 全形状，未知键 fail-closed 拒绝）：
 * <pre>
 * {
 *   "entry_strategies": ["ma_golden_cross"],   // 缺省 = [strategy_ref]
 *   "exit_strategies":  ["ma_golden_cross"],   // 缺省 = [strategy_ref]
 *   "params": { "&lt;strategyId&gt;": {..raw params..} },   // 按 schema 校验（StrategyParams）
 *   "matcher": { "matching": "OPEN_T_PLUS_1", "fees_pct": 0.0002, ... },
 *   "symbols":  ["600519.SH"],                 // 缺省/空 = 全市场（enriched 分区内标的）
 *   "start_date": "2026-01-05"                 // 缺省 = 注册创建日（北京时区）
 * }
 * </pre>
 *
 * <p>校验序 = normalize（补缺省）→ validate（策略 id 存在性 / params 对 schema /
 * matcher 字段白名单与取值 / 日期形态），任一不过抛 BizException（400 族，
 * {@link TrackErrors}）——fail-closed，不补默认值冒充。
 */
public record TrackParams(
        List<String> entryStrategies,
        List<String> exitStrategies,
        Map<String, Map<String, Object>> rawParams,
        MatcherConfig matcher,
        List<String> symbols,
        LocalDate startDate) {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    /** 快照顶层键白名单（未知键 fail-closed 拒绝——拼写错误静默丢弃 = 静默变口径）。 */
    private static final Set<String> SNAPSHOT_KEYS = Set.of(
            "strategy_ref", "entry_strategies", "exit_strategies", "params",
            "matcher", "symbols", "start_date");

    /**
     * 快照 jsonb 文本 → 解析 + 全量校验（回调执行路径）。strategy_ref 落在
     * track_registrations.strategy_ref 列（快照内亦冗余一份，见
     * {@code TrackRegistrationExe} snapshotJson）——执行时以列值为准。
     */
    public static TrackParams parseSnapshot(String paramsJson, StrategyRegistry registry,
                                            String strategyRef) {
        Map<String, Object> body;
        try {
            body = JSON.readValue(paramsJson == null ? "{}" : paramsJson, MAP);
        } catch (Exception e) {
            throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                    "参数快照 JSON 解析失败: " + TrackErrors.safe(e.getMessage()));
        }
        for (String key : body.keySet()) {
            if (!SNAPSHOT_KEYS.contains(key)) {
                throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                        "快照未知字段: " + TrackErrors.safe(key));
            }
        }
        return parse(body, registry, strategyRef);
    }

    /**
     * 创建请求体 → 解析 + 校验（strategyRef 为请求体顶层必填主策略引用）。
     *
     * @param strategyRef 主策略引用（adapter 层已取出；null/空白 = 请求缺字段）
     */
    public static TrackParams parse(Map<String, Object> body, StrategyRegistry registry,
                                    String strategyRef) {
        if (strategyRef == null || strategyRef.isBlank()) {
            throw new BizException(TrackErrors.STRATEGY_UNKNOWN, "strategy_ref 缺失");
        }
        requireStrategy(strategyRef, registry, "strategy_ref");
        List<String> entry = strategyList(body.get("entry_strategies"), registry,
                "entry_strategies", strategyRef);
        List<String> exit = strategyList(body.get("exit_strategies"), registry,
                "exit_strategies", strategyRef);

        // params：键必须为已涉及策略；值对 schema fail-closed 校验（现算丢弃——
        // 快照存 raw，执行时重放同一条校验路径）
        Map<String, Map<String, Object>> rawParams = new LinkedHashMap<>();
        if (body.get("params") instanceof Map<?, ?> raw) {
            for (Map.Entry<?, ?> entry1 : raw.entrySet()) {
                String id = String.valueOf(entry1.getKey());
                requireStrategy(id, registry, "params." + id);
                if (!(entry1.getValue() == null || entry1.getValue() instanceof Map<?, ?>)) {
                    throw new BizException(TrackErrors.PARAMS_INVALID,
                            "params." + id + " 必须为对象");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> raw0 = (Map<String, Object>) entry1.getValue();
                Map<String, Object> normalized = raw0 == null ? Map.of() : raw0;
                validated(registry, id, normalized);
                rawParams.put(id, normalized);
            }
        }

        MatcherConfig matcher = matcherOf(body.get("matcher"));

        List<String> symbols = new ArrayList<>();
        if (body.get("symbols") instanceof List<?> raw) {
            for (Object item : raw) {
                String symbol = item == null ? "" : String.valueOf(item).trim();
                if (symbol.isEmpty()) {
                    throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                            "symbols 含空白标的");
                }
                symbols.add(symbol);
            }
        } else if (body.get("symbols") != null) {
            throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID, "symbols 必须为数组");
        }

        LocalDate startDate = null;
        Object rawStart = body.get("start_date");
        if (rawStart != null) {
            try {
                startDate = LocalDate.parse(String.valueOf(rawStart));
            } catch (DateTimeParseException e) {
                throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                        "start_date 非 ISO 日期: " + TrackErrors.safe(String.valueOf(rawStart)));
            }
        }
        return new TrackParams(entry, exit, Map.copyOf(rawParams), matcher,
                List.copyOf(symbols), startDate);
    }

    /** 快照 → 矩阵编排参数（StrategyBacktestService.params 消费形态；执行时重放校验）。 */
    public Map<String, StrategyParams> resolvedParams(StrategyRegistry registry) {
        Map<String, StrategyParams> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : rawParams.entrySet()) {
            resolved.put(entry.getKey(),
                    validated(registry, entry.getKey(), entry.getValue()));
        }
        return resolved;
    }

    /** schema 校验（IllegalArgumentException → 400 TRACK-002，fail-closed 归一）。 */
    private static StrategyParams validated(StrategyRegistry registry, String id,
                                            Map<String, Object> raw) {
        try {
            return StrategyParams.of(registry.get(id).paramsSchema(), raw);
        } catch (IllegalArgumentException e) {
            throw new BizException(TrackErrors.PARAMS_INVALID,
                    "params." + id + " 校验失败: " + e.getMessage());
        }
    }

    private static void requireStrategy(String id, StrategyRegistry registry, String field) {
        if (registry.find(id).isEmpty()) {
            throw TrackErrors.strategyUnknown(field + ": " + id);
        }
    }

    private static List<String> strategyList(Object raw, StrategyRegistry registry,
                                             String field, String fallback) {
        if (raw == null) {
            return List.of(fallback);
        }
        if (!(raw instanceof List<?> list)) {
            throw new BizException(TrackErrors.STRATEGY_UNKNOWN, field + " 必须为数组");
        }
        if (list.isEmpty()) {
            return List.of(fallback);
        }
        List<String> ids = new ArrayList<>();
        for (Object item : list) {
            String id = String.valueOf(item);
            requireStrategy(id, registry, field);
            ids.add(id);
        }
        return List.copyOf(ids);
    }

    /** matcher 白名单解析（未知键 fail-closed；枚举大小写不敏感，数值形态错误 400）。 */
    private static MatcherConfig matcherOf(Object raw) {
        if (raw == null) {
            return MatcherConfig.defaults();
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new BizException(TrackErrors.MATCHER_INVALID, "matcher 必须为对象");
        }
        MatcherConfig.Builder builder = MatcherConfig.builder();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object value = entry.getValue();
            switch (key) {
                case "matching" -> builder.matching(fillPolicy(value, "matching"));
                case "entry_fill" -> builder.entryFill(fillPolicy(value, "entry_fill"));
                case "exit_fill" -> builder.exitFill(fillPolicy(value, "exit_fill"));
                case "fees_pct" -> builder.feesPct(decimal(value, "fees_pct").doubleValue());
                case "commission_pct" -> builder.commissionPct(nullableDecimal(value, "commission_pct"));
                case "stamp_tax_pct" -> builder.stampTaxPct(nullableDecimal(value, "stamp_tax_pct"));
                case "slippage_bps" -> builder.slippageBps(decimal(value, "slippage_bps").doubleValue());
                case "stop_loss_pct" -> builder.stopLossPct(nullableDecimal(value, "stop_loss_pct"));
                case "take_profit_pct" -> builder.takeProfitPct(nullableDecimal(value, "take_profit_pct"));
                case "trailing_stop_pct" -> builder.trailingStopPct(nullableDecimal(value, "trailing_stop_pct"));
                case "trailing_take_profit" -> {
                    if (!(value instanceof Map<?, ?> tt)) {
                        throw new BizException(TrackErrors.MATCHER_INVALID,
                                "trailing_take_profit 必须为对象 {activate_pct, drawdown_pct}");
                    }
                    Double activate = nullableDecimal(tt.get("activate_pct"),
                            "trailing_take_profit.activate_pct");
                    Double drawdown = nullableDecimal(tt.get("drawdown_pct"),
                            "trailing_take_profit.drawdown_pct");
                    // 成对语义：只给一侧会让快照序列化时 Map.of 拒 null 值（NPE→500），
                    // 创建面 fail-closed 归一为 400
                    if ((activate == null) != (drawdown == null)) {
                        throw new BizException(TrackErrors.MATCHER_INVALID,
                                "trailing_take_profit 需同时给出 activate_pct 与 drawdown_pct");
                    }
                    if (activate != null && (activate <= 0 || drawdown <= 0)) {
                        throw new BizException(TrackErrors.MATCHER_INVALID,
                                "trailing_take_profit 阈值须为正数");
                    }
                    builder.trailingTakeProfit(activate, drawdown);
                }
                case "max_hold_days" -> {
                    Double hold = nullableDecimal(value, "max_hold_days");
                    if (hold != null) {
                        // 拒小数静默截断（2.9 → 2 的隐式变口径）
                        if (hold != Math.rint(hold)) {
                            throw new BizException(TrackErrors.MATCHER_INVALID,
                                    "max_hold_days 须为整数: "
                                            + TrackErrors.safe(String.valueOf(value)));
                        }
                        builder.maxHoldDays((int) hold.doubleValue());
                    }
                }
                case "max_positions" -> builder.maxPositions(decimal(value, "max_positions").intValue());
                case "max_exposure_pct" -> builder.maxExposurePct(decimal(value, "max_exposure_pct").doubleValue());
                case "score_min" -> builder.scoreMin(nullableDecimal(value, "score_min"));
                case "score_max" -> builder.scoreMax(nullableDecimal(value, "score_max"));
                case "initial_capital" -> builder.initialCapital(decimal(value, "initial_capital").doubleValue());
                case "position_sizing" -> builder.positionSizing(positionSizing(value));
                default -> throw new BizException(TrackErrors.MATCHER_INVALID,
                        "matcher 未知字段: " + TrackErrors.safe(key));
            }
        }
        MatcherConfig config = builder.build();
        validateDomain(config);
        return config;
    }

    /** 数值域创建面校验（引擎侧部分 clamp，费用/资金/槽位不设防——在此拒明显非法值）。 */
    private static void validateDomain(MatcherConfig config) {
        requireDomain(config.feesPct() >= 0, "fees_pct 须 ≥ 0");
        requireDomain(config.slippageBps() >= 0, "slippage_bps 须 ≥ 0");
        requireDomain(config.commissionPct() == null || config.commissionPct() >= 0,
                "commission_pct 须 ≥ 0");
        requireDomain(config.stampTaxPct() == null || config.stampTaxPct() >= 0,
                "stamp_tax_pct 须 ≥ 0");
        requireDomain(config.initialCapital() > 0, "initial_capital 须 > 0");
        requireDomain(config.maxPositions() >= 1, "max_positions 须 ≥ 1");
        requireDomain(config.maxExposurePct() > 0 && config.maxExposurePct() <= 1,
                "max_exposure_pct 须 ∈ (0, 1]");
        requireDomain(config.maxHoldDays() == null || config.maxHoldDays() >= 1,
                "max_hold_days 须 ≥ 1（整数）");
        requireDomain(config.stopLossPct() == null || config.stopLossPct() >= 0,
                "stop_loss_pct 须 ≥ 0");
        requireDomain(config.takeProfitPct() == null || config.takeProfitPct() >= 0,
                "take_profit_pct 须 ≥ 0");
        requireDomain(config.trailingStopPct() == null || config.trailingStopPct() >= 0,
                "trailing_stop_pct 须 ≥ 0");
    }

    private static void requireDomain(boolean ok, String message) {
        if (!ok) {
            throw new BizException(TrackErrors.MATCHER_INVALID, message);
        }
    }

    private static MatcherConfig.FillPolicy fillPolicy(Object value, String field) {
        // open_t+1 / open-t-1 / OPEN_T_PLUS_1 形态归一
        String text = String.valueOf(value).toUpperCase(Locale.ROOT)
                .replace('-', '_').replace("+", "_PLUS_");
        try {
            return MatcherConfig.FillPolicy.valueOf(text);
        } catch (IllegalArgumentException e) {
            throw new BizException(TrackErrors.MATCHER_INVALID,
                    field + " 非法 (close_t | open_t+1): " + value);
        }
    }

    private static MatcherConfig.PositionSizing positionSizing(Object value) {
        String text = String.valueOf(value).toUpperCase(Locale.ROOT);
        try {
            return MatcherConfig.PositionSizing.valueOf(text);
        } catch (IllegalArgumentException e) {
            throw new BizException(TrackErrors.MATCHER_INVALID,
                    "position_sizing 非法 (equal | score_weight): " + value);
        }
    }

    private static Double decimal(Object value, String field) {
        double parsed;
        if (value instanceof Number number) {
            parsed = number.doubleValue();
        } else {
            try {
                parsed = Double.parseDouble(String.valueOf(value));
            } catch (NumberFormatException e) {
                throw new BizException(TrackErrors.MATCHER_INVALID,
                        field + " 非数值: " + TrackErrors.safe(String.valueOf(value)));
            }
        }
        // NaN/Infinity 可穿透 Double.parseDouble——jsonb 落库才炸（500），创建面
        // fail-closed 归一 400（审查修复）
        if (!Double.isFinite(parsed)) {
            throw new BizException(TrackErrors.MATCHER_INVALID,
                    field + " 非有限数值: " + TrackErrors.safe(String.valueOf(value)));
        }
        return parsed;
    }

    private static Double nullableDecimal(Object value, String field) {
        return value == null ? null : decimal(value, field);
    }
}
