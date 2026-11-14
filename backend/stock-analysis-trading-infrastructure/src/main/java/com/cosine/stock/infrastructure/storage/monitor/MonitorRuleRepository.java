package com.cosine.stock.infrastructure.storage.monitor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * monitor_rules 访问（票 M3-03，V13 单表；JdbcTemplate 纯 store——
 * 「完整规则 jsonb + created_at 倒序 + (user_id,id) 复合主键」的读写形
 * 与 ScreenerRunRepository/WatchlistRepository 同款）。
 *
 * <p>jsonb 双向（ADR 惯例，见 ScreenerRunRepository）：写侧连接串
 * stringtype=unspecified + 显式 {@code ?::jsonb}（JSON 文本解析为 jsonb，杜绝
 * to_jsonb(text) 的字符串标量双重编码）；读侧 {@code ::text} 取回 JSON 文本，
 * 不经 PGobject（无需注册读取 Converter）。
 *
 * <p>语义：id = TSP ID_RE 形态字符串；主键 (user_id, id)——同 id 跨用户互不冲突
 * （TSP 每用户独立目录的同构投影）；写语义为 <b>upsert</b>（TSP save_one 同语义：
 * 同 id 覆盖，created_at 建后不变）；列表序 = created_at DESC, id DESC
 * （TSP sort by created_at reverse 的确定性兜底）。用户隔离：全部读写谓词携带 user_id。
 */
@Repository
public class MonitorRuleRepository {

    private final JdbcTemplate jdbc;

    public MonitorRuleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单条规则行（ruleJson 为完整 MonitorRule JSON 文本）。 */
    public record MonitorRuleRow(String id, long userId, String ruleJson, boolean enabled,
                                 Instant createdAt, Instant updatedAt) {
    }

    /** 该用户全部规则（created_at 倒序 = TSP 列表序；同秒插入按 id DESC 兜底）。 */
    public List<MonitorRuleRow> rules(long userId) {
        return jdbc.query("""
                SELECT id, user_id, rule::text AS rule, enabled, created_at, updated_at
                FROM monitor_rules
                WHERE user_id = ?
                ORDER BY created_at DESC, id DESC
                """, (rs, i) -> row(rs), userId);
    }

    /** 全用户启用规则（票 M3-05 引擎单轮评估入口；user_id 升序保证分组分组稳定）。 */
    public List<MonitorRuleRow> enabledRulesForAllUsers() {
        return jdbc.query("""
                SELECT id, user_id, rule::text AS rule, enabled, created_at, updated_at
                FROM monitor_rules
                WHERE enabled = true
                ORDER BY user_id ASC, id ASC
                """, (rs, i) -> row(rs));
    }

    /** 单条规则（用户隔离；无 → empty）。 */
    public Optional<MonitorRuleRow> rule(long userId, String id) {
        List<MonitorRuleRow> hits = jdbc.query("""
                SELECT id, user_id, rule::text AS rule, enabled, created_at, updated_at
                FROM monitor_rules
                WHERE user_id = ? AND id = ?
                """, (rs, i) -> row(rs), userId, id);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 该用户规则总数（per-user 上限护栏的计数来源）。 */
    public long count(long userId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM monitor_rules WHERE user_id = ?", Long.class, userId);
        return count == null ? 0L : count;
    }

    /** upsert（TSP save_one 同语义：同 id 覆盖 rule/enabled；created_at 保留建行值）。 */
    public void upsert(long userId, String id, String ruleJson, boolean enabled) {
        jdbc.update("""
                INSERT INTO monitor_rules (user_id, id, rule, enabled, created_at, updated_at)
                VALUES (?, ?, ?::jsonb, ?, now(), now())
                ON CONFLICT (user_id, id) DO UPDATE
                    SET rule = EXCLUDED.rule, enabled = EXCLUDED.enabled, updated_at = now()
                """, userId, id, ruleJson, enabled);
    }

    /** 删除单条（返回删除行数；跨用户/不存在 → 0，由 app 层归口 400）。 */
    public int delete(long userId, String id) {
        return jdbc.update("DELETE FROM monitor_rules WHERE user_id = ? AND id = ?", userId, id);
    }

    private static MonitorRuleRow row(ResultSet rs) throws SQLException {
        return new MonitorRuleRow(rs.getString("id"), rs.getLong("user_id"), rs.getString("rule"),
                rs.getBoolean("enabled"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
