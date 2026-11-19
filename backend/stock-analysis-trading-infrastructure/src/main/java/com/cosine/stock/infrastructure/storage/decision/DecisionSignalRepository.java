package com.cosine.stock.infrastructure.storage.decision;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * decision_signals 存储（V33，候选票 03 决策信号闭环）。系统级产物（同 reports）；
 * eval_Nd 为 JSONB——完整 jsonb + 显式 {@code ?::jsonb} 写 / {@code ::text} 读
 * （ReportRepository V24 同款，stringtype=unspecified 连接串）。
 *
 * <p>行生命周期：抽取落库（pending）→ 盘后评估逐视野回填（partial）→ 四视野齐（done）；
 * 基准交易日无该标的 enriched 收盘 → no_base（终态，不参与统计）。
 */
@Repository
public class DecisionSignalRepository {

    /** 前向评估视野（交易日数）。 */
    public static final int[] HORIZONS = {1, 3, 5, 10};

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public DecisionSignalRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 信号行（eval 列为 JSON 原串，未评估为 null；护栏四列 V34）。 */
    public record SignalRow(long id, String reportId, String symbol, LocalDate tradeDate,
                            String period, String action, Integer score, String confidence,
                            Double entryPrice, Double stopPrice, Double targetPrice1,
                            Double targetPrice2, Double baseClose, String evalStatus,
                            String eval1d, String eval3d, String eval5d, String eval10d,
                            String scale, Integer rawScore, String guardrailReason,
                            boolean stopBackfilled) {
    }

    /**
     * 单视野评估值（落 JSONB 的形态；hit=null = watch 无方向不参与统计）。
     * 线格式键 snake_case（@JsonProperty 显式——Jackson3 record 组件按 accessor 名
     * 序列化的驼峰坑第 N 例，见 AGENTS.md 工程约定）。
     *
     * <p>[M18-P1] {@code four_price} = 四价触达块（buy 且 stop/target_1 在盘才有；
     * 键集见 Exe fourPriceBlock——entry_touched/stop_hit/stop_day/target1_hit/
     * target1_day/target2_hit/target2_day/first_touch）。缺价不造 false：缺 = 键缺，
     * false 是事实。旧数据无该键 → 读回 null（兼容）。
     *
     * <p>[M25-P1 修] {@code four_price} 组件级 {@code @JsonInclude(NON_NULL)}：不加时
     * null 会被序列化成 {@code "four_price": null} —— JSONB 里的<b>字面量 null</b>
     * 不是 SQL NULL，统计端 {@code ->} 提取得 JSON null 后 Jackson 读回 Java null →
     * 聚合 NPE → {@code GET /api/decision-signals} 500（非 buy 信号恒触发）。契约是
     * 「缺 = 键缺」，省略 null 键才是正确形态。<b>只作用于该组件</b>——record 级
     * NON_NULL 会连 {@code hit: null}（watch 无方向的事实值）一起吞掉，破坏既有契约。
     */
    public record HorizonEval(
            Double close,
            @JsonProperty("ret_pct") Double retPct,
            Boolean hit,
            @JsonProperty("four_price")
            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> fourPrice) {

        /** 旧三参形态（无四价块）——既有调用点零改动。 */
        public HorizonEval(Double close, Double retPct, Boolean hit) {
            this(close, retPct, hit, null);
        }
    }

    public void insert(String reportId, String symbol, LocalDate tradeDate, String period,
                       String action, Integer score, String confidence, Double entryPrice,
                       Double stopPrice, Double targetPrice1, Double targetPrice2,
                       String scale, Integer rawScore, String guardrailReason,
                       boolean stopBackfilled) {
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO decision_signals
                        (report_id, symbol, trade_date, period, action, score, confidence,
                         entry_price, stop_price, target_price_1, target_price_2,
                         scale, raw_score, guardrail_reason, stop_backfilled)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """);
            ps.setString(1, reportId);
            ps.setString(2, symbol);
            ps.setObject(3, tradeDate);
            ps.setString(4, period);
            ps.setString(5, action);
            ps.setObject(6, score);
            ps.setString(7, confidence);
            setDoubleIfPresent(ps, 8, entryPrice);
            setDoubleIfPresent(ps, 9, stopPrice);
            setDoubleIfPresent(ps, 10, targetPrice1);
            setDoubleIfPresent(ps, 11, targetPrice2);
            ps.setString(12, scale);
            ps.setObject(13, rawScore);
            ps.setString(14, guardrailReason);
            ps.setBoolean(15, stopBackfilled);
            return ps;
        });
    }

    /** 全部信号（列表序 = trade_date DESC, id DESC，limit 钳制 1-500）。 */
    public List<SignalRow> findRecent(int limit) {
        int n = Math.max(1, Math.min(500, limit));
        return jdbc.query("""
                SELECT id, report_id, symbol, trade_date, period, action, score, confidence,
                       entry_price, stop_price, target_price_1, target_price_2, base_close,
                       eval_status, eval_1d::text, eval_3d::text, eval_5d::text, eval_10d::text,
                       scale, raw_score, guardrail_reason, stop_backfilled
                FROM decision_signals
                ORDER BY trade_date DESC, id DESC
                LIMIT ?
                """, (rs, i) -> row(rs), n);
    }

    /** 待评估信号（pending/partial；含 no_base 之外的进行中状态）。 */
    public List<SignalRow> findPending() {
        return jdbc.query("""
                SELECT id, report_id, symbol, trade_date, period, action, score, confidence,
                       entry_price, stop_price, target_price_1, target_price_2, base_close,
                       eval_status, eval_1d::text, eval_3d::text, eval_5d::text, eval_10d::text,
                       scale, raw_score, guardrail_reason, stop_backfilled
                FROM decision_signals
                WHERE eval_status IN ('pending', 'partial')
                ORDER BY trade_date ASC, id ASC
                """, (rs, i) -> row(rs));
    }

    public Optional<SignalRow> byReportId(String reportId) {
        List<SignalRow> hits = jdbc.query("""
                SELECT id, report_id, symbol, trade_date, period, action, score, confidence,
                       entry_price, stop_price, target_price_1, target_price_2, base_close,
                       eval_status, eval_1d::text, eval_3d::text, eval_5d::text, eval_10d::text,
                       scale, raw_score, guardrail_reason, stop_backfilled
                FROM decision_signals
                WHERE report_id = ?
                """, (rs, i) -> row(rs), reportId);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 单视野评估写回 + 状态推进（调用方负责状态机语义）。 */
    public void updateEval(long id, int horizon, HorizonEval eval, String newStatus) {
        String col = "eval_" + horizon + "d";
        jdbc.update("UPDATE decision_signals SET " + col + " = ?::jsonb, eval_status = ? WHERE id = ?",
                json(eval), newStatus, id);
    }

    public void updateBaseClose(long id, double baseClose) {
        jdbc.update("UPDATE decision_signals SET base_close = ? WHERE id = ?", baseClose, id);
    }

    public void updateStatus(long id, String status) {
        jdbc.update("UPDATE decision_signals SET eval_status = ? WHERE id = ?", status, id);
    }

    /** 按 action 聚合的 hit/miss 原始计数（Beta 先验在应用层算）。 */
    public record ActionTally(String action, int hits, int misses) {
    }

    public List<ActionTally> tallyByAction() {
        return jdbc.query("""
                SELECT action,
                       COALESCE(SUM(CASE WHEN v.hit IS TRUE THEN 1 ELSE 0 END), 0) AS hits,
                       COALESCE(SUM(CASE WHEN v.hit IS FALSE THEN 1 ELSE 0 END), 0) AS misses
                FROM decision_signals,
                     LATERAL (VALUES
                        (eval_1d::text), (eval_3d::text), (eval_5d::text), (eval_10d::text)
                     ) AS h(json)
                CROSS JOIN LATERAL (
                    SELECT (h.json::jsonb ->> 'hit')::boolean AS hit
                    WHERE h.json IS NOT NULL
                ) AS v
                WHERE eval_status IN ('partial', 'done')
                GROUP BY action
                """, (rs, i) -> new ActionTally(rs.getString("action"),
                rs.getInt("hits"), rs.getInt("misses")));
    }

    /**
     * done/partial 行的四价触达块收集（eval 四视野 LATERAL 展开，同 tallyByAction 模式）。
     *
     * <p>[M25-P1 修] 判空必须用 {@code jsonb_typeof(v.fp) = 'object'} 而非
     * {@code v.fp IS NOT NULL}：序列化写入的 {@code "four_price": null} 在 JSONB 里
     * 是<b>字面量 null</b>（JSONB 的 null 不是 SQL NULL），{@code ->} 提取后仍通过
     * {@code IS NOT NULL}，随后 Jackson 反序列化成 Java {@code null} → 聚合端 NPE →
     * {@code GET /api/decision-signals} 500。非 buy 信号（watch/hold/sell）恒走这条
     * 路径，是真实会触发面。
     */
    public List<Map<String, Object>> collectFourPrice() {
        return jdbc.query("""
                SELECT v.fp::text AS fp
                FROM decision_signals,
                     LATERAL (VALUES
                        (eval_1d::text), (eval_3d::text), (eval_5d::text), (eval_10d::text)
                     ) AS h(json)
                CROSS JOIN LATERAL (
                    SELECT h.json::jsonb -> 'four_price' AS fp WHERE h.json IS NOT NULL
                ) AS v
                WHERE eval_status IN ('partial', 'done') AND jsonb_typeof(v.fp) = 'object'
                """, (rs, i) -> {
            try {
                Map<String, Object> parsed = objectMapper.readValue(rs.getString("fp"),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
                return parsed == null ? Map.of() : parsed;   // 双保险：损坏/空块不阻断统计
            } catch (Exception e) {
                return Map.of();
            }
        });
    }

    private static SignalRow row(ResultSet rs) throws SQLException {
        return new SignalRow(rs.getLong("id"), rs.getString("report_id"), rs.getString("symbol"),
                rs.getDate("trade_date").toLocalDate(), rs.getString("period"),
                rs.getString("action"), (Integer) rs.getObject("score"),
                rs.getString("confidence"), (Double) rs.getObject("entry_price"),
                (Double) rs.getObject("stop_price"), (Double) rs.getObject("target_price_1"),
                (Double) rs.getObject("target_price_2"), (Double) rs.getObject("base_close"),
                rs.getString("eval_status"), rs.getString("eval_1d"),
                rs.getString("eval_3d"), rs.getString("eval_5d"), rs.getString("eval_10d"),
                rs.getString("scale"), (Integer) rs.getObject("raw_score"),
                rs.getString("guardrail_reason"), rs.getBoolean("stop_backfilled"));
    }

    private String json(HorizonEval eval) {
        try {
            return objectMapper.writeValueAsString(eval);
        } catch (Exception e) {
            throw new IllegalStateException("horizon eval serialize failed", e);
        }
    }

    /** nullable double 列写法（ps.setX(null) 无重载，归口此处）。 */
    private static void setDoubleIfPresent(PreparedStatement ps, int index, Double value)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DOUBLE);
        } else {
            ps.setDouble(index, value);
        }
    }
}
