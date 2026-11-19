package com.cosine.stock.infrastructure.storage.screener;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * screener_hit_evals 存储（V41，M16-P3 选股命中回灌统计）。
 *
 * <p><b>红线纪律</b>：本表只存「信号 → 事实」对账结果，无权重/评分/校准列——
 * 统计如实呈现，绝不回流影响选股或交易决策（荐股红线推论；DSA 的自动校准面
 * 明确不吸收）。
 *
 * <p>幂等：{@code UNIQUE(user_id, strategy_key, as_of, symbol, horizon)} +
 * upsert（重跑结算只覆盖未 done 行，已 done 不重算——前向收益一旦固化即事实）。
 */
@Repository
public class ScreenerHitEvalRepository {

    /** 前向评估视野（交易日数；与 DecisionSignalRepository.HORIZONS 同口径）。 */
    public static final int[] HORIZONS = {1, 3, 5, 10};

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ScreenerHitEvalRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 单视野评估值（JSONB 形态）。键 snake_case 显式映射——Jackson3 record
     * 组件默认按 accessor 名序列化成驼峰（AGENTS.md 工程约定第 N 例）。
     */
    public record HitEval(
            Double close,
            @JsonProperty("ret_pct") Double retPct,
            Boolean hit,
            @JsonProperty("excess_pct") Double excessPct) {
    }

    /** 待结算行（枚举已入表的命中标的，eval 尚未落定）。 */
    public record PendingRow(long id, long userId, String strategyKey, LocalDate asOf,
                             String symbol, int horizon, Double baseClose) {
    }

    /** 统计聚合行（按策略 × 视野）。 */
    public record HitStatRow(String strategyKey, int horizon, long total, long hits,
                             long misses, Double avgRetPct, Double avgExcessPct) {
    }

    /**
     * 幂等插入：命中标的首次出现建 pending 行；已存在则不动（返回 false）。
     * baseClose=null 时该视野行直接 no_base（终态，不参与统计）。
     */
    public boolean insertIfAbsent(long userId, String strategyKey, LocalDate asOf,
                                  String symbol, int horizon, Double baseClose) {
        String status = baseClose == null ? "no_base" : "pending";
        int rows = jdbc.update("""
                INSERT INTO screener_hit_evals
                    (user_id, strategy_key, as_of, symbol, horizon, base_close, eval_status)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (user_id, strategy_key, as_of, symbol, horizon) DO NOTHING
                """, userId, strategyKey, java.sql.Date.valueOf(asOf), symbol, horizon,
                baseClose, status);
        return rows > 0;
    }

    /** 回填单视野结果（status 与 eval 同写；settled_at 落定时刻）。 */
    public void settle(long id, HitEval eval, String status) {
        try {
            jdbc.update("""
                    UPDATE screener_hit_evals
                       SET eval = ?::jsonb, eval_status = ?, settled_at = now()
                     WHERE id = ?
                    """, objectMapper.writeValueAsString(eval), status, id);
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            throw new IllegalStateException("screener hit eval serialize failed", e);
        }
    }

    /** 待结算行：onlyAsOf 为 null 取全部 pending；否则限该数据日。<b>不含 no_base</b>。 */
    public List<PendingRow> findPending(LocalDate onlyAsOf) {
        String sql = """
                SELECT id, user_id, strategy_key, as_of, symbol, horizon, base_close
                  FROM screener_hit_evals
                 WHERE eval_status = 'pending'
                """ + (onlyAsOf == null ? "" : " AND as_of = ?") + " ORDER BY as_of, id";
        var args = onlyAsOf == null ? new Object[0] : new Object[] {java.sql.Date.valueOf(onlyAsOf)};
        return jdbc.query(sql, (rs, i) -> new PendingRow(
                rs.getLong("id"), rs.getLong("user_id"), rs.getString("strategy_key"),
                rs.getDate("as_of").toLocalDate(), rs.getString("symbol"),
                rs.getInt("horizon"),
                rs.getObject("base_close") == null ? null : rs.getDouble("base_close")), args);
    }

    /** 统计聚合：按策略 × 视野计数与均值（只统计 done 行；样本数如实返回）。 */
    public java.util.List<HitStatRow> tally(long userId, String strategyKey) {
        // 注意：JSONB 存在运算符「?」会被 JdbcTemplate 当占位符（"未设定参数值"）——
        // 一律用 jsonb_exists() 函数形式（M16-P3 实测踩坑）
        String sql = """
                SELECT strategy_key, horizon,
                       COUNT(*)                                              AS total,
                       COUNT(*) FILTER (WHERE (eval->>'hit')::boolean)        AS hits,
                       COUNT(*) FILTER (WHERE (eval->>'hit')::boolean = false) AS misses,
                       AVG((eval->>'ret_pct')::double precision)             AS avg_ret_pct,
                       AVG((eval->>'excess_pct')::double precision)          AS avg_excess_pct
                  FROM screener_hit_evals
                 WHERE user_id = ? AND eval_status = 'done'
                   AND jsonb_exists(eval, 'hit') AND eval->>'hit' IS NOT NULL
                """ + (strategyKey == null ? "" : " AND strategy_key = ? ") + """
                 GROUP BY strategy_key, horizon
                 ORDER BY strategy_key, horizon
                """;
        var args = strategyKey == null ? new Object[] {userId} : new Object[] {userId, strategyKey};
        return jdbc.query(sql, (rs, i) -> new HitStatRow(
                rs.getString("strategy_key"), rs.getInt("horizon"),
                rs.getLong("total"), rs.getLong("hits"), rs.getLong("misses"),
                rs.getObject("avg_ret_pct") == null ? null : rs.getDouble("avg_ret_pct"),
                rs.getObject("avg_excess_pct") == null ? null : rs.getDouble("avg_excess_pct")),
                args);
    }

    /** 已结算覆盖：最新 settled_at（移动端「上次结算时间」；无行 null）。 */
    public Instant latestSettledAt(long userId) {
        return jdbc.query("SELECT MAX(settled_at) AS ts FROM screener_hit_evals WHERE user_id = ?",
                        (rs, i) -> rs.getTimestamp("ts"), userId).stream()
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .map(java.sql.Timestamp::toInstant)
                .orElse(null);
    }
}
