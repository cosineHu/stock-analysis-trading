package com.cosine.stock.infrastructure.storage.report;

import com.cosine.stock.domain.report.Provenance;
import com.cosine.stock.domain.report.Report;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

/**
 * reports 表访问（票 M5-03，V24；JdbcTemplate 纯 store——MiningRunIndexRepository
 * 同款：完整 jsonb + 显式 {@code ?::jsonb} 写 / {@code ::text} 读，stringtype=
 * unspecified 连接串）。写入端 = 票04 调度编排链（app 层渲染后直接落库），本仓储
 * 只承载落库与只读查询（列表 trade_date DESC 分页 / id 定位 / 探针清理 deleteById）。
 *
 * <p>provenance（披露五元组）序列化面在本仓储：domain 值对象零 Jackson 注解，
 * 手工 ObjectNode snake_case 键（data_coverage/confidence/generated_at/model/
 * risk_notice）双向转换——缺字段读回 null，缺一与否由 {@link Provenance#missingFields()}
 * 在消费面 fail-closed 判定，不静默补零。
 *
 * <p>系统级产物（V24 迁移头）：非 per-user，无用户隔离谓词——全登录用户可读。
 * UNIQUE(period, trade_date) 冲突以 DataIntegrityViolationException 冒泡（票04
 * 编排语义决定覆盖或拒绝，本仓储不提供 upsert）。
 */
@Repository
public class ReportRepository {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;

    public ReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 落库一份日报（id 由服务端门房生成后随聚合传入，PK 冲突即重复 fail-closed）。
     * created_at/updated_at 由 now() 供给（落库前态允许 null，不外传生成值）。
     */
    public void insert(Report report) {
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO reports (id, period, trade_date, title, content_html, provenance,
                                         created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb, now(), now())
                    """);
            ps.setString(1, report.id());
            ps.setString(2, report.period());
            ps.setObject(3, report.tradeDate());
            ps.setString(4, report.title());
            ps.setString(5, report.contentHtml());
            ps.setString(6, provenanceJson(report.provenance()));
            return ps;
        });
    }

    /** 单条日报（id 定位；不存在 → empty）。 */
    public Optional<Report> findById(String id) {
        List<Report> hits = jdbc.query("""
                SELECT id, period, trade_date, title, content_html, provenance::text AS provenance,
                       created_at, updated_at
                FROM reports
                WHERE id = ?
                """, ROW_MAPPER, id);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.getFirst());
    }

    /**
     * 时段+交易日定位（票 M5-04 幂等复用面，新增方法不改既有签名）：
     * UNIQUE(period, trade_date) 半键查询——调度重触发/并发落库前先查，
     * 命中即复用既有报告不重复生成；不存在 → empty。
     */
    public Optional<Report> findByPeriodAndTradeDate(String period, LocalDate tradeDate) {
        List<Report> hits = jdbc.query("""
                SELECT id, period, trade_date, title, content_html, provenance::text AS provenance,
                       created_at, updated_at
                FROM reports
                WHERE period = ? AND trade_date = ?
                """, ROW_MAPPER, period, Date.valueOf(tradeDate));
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.getFirst());
    }

    /** 日报列表（分页，trade_date DESC——id 为同日稳定次序）。 */
    public List<Report> list(int page, int size) {
        int pageSize = Math.max(1, size);
        int offset = Math.max(0, page) * pageSize;
        return jdbc.query("""
                SELECT id, period, trade_date, title, content_html, provenance::text AS provenance,
                       created_at, updated_at
                FROM reports
                ORDER BY trade_date DESC, id ASC
                LIMIT ? OFFSET ?
                """, ROW_MAPPER, pageSize, offset);
    }

    /** 全量计数（列表分页面 total）。 */
    public long count() {
        Long total = jdbc.queryForObject("SELECT count(*) FROM reports", Long.class);
        return total == null ? 0 : total;
    }

    // ─────────────────────────────────────────────── 知识库面（§10.9 雏形）

    /** 知识库条目行（conclusion 为 jsonb 原串；未写结论 → null）。 */
    public record KnowledgeEntry(String id, String period, LocalDate tradeDate, String title,
                                 String conclusionJson) {
    }

    private static final org.springframework.jdbc.core.RowMapper<KnowledgeEntry> KNOWLEDGE_MAPPER =
            (rs, i) -> new KnowledgeEntry(rs.getString("id"), rs.getString("period"),
                    rs.getObject("trade_date", LocalDate.class), rs.getString("title"),
                    rs.getString("conclusion"));

    /** 知识库列表（trade_date DESC，limit 钳制在调用方）。 */
    public List<KnowledgeEntry> listKnowledge(int limit) {
        return jdbc.query("""
                SELECT id, period, trade_date, title, conclusion::text AS conclusion
                FROM reports
                ORDER BY trade_date DESC, id ASC
                LIMIT ?
                """, KNOWLEDGE_MAPPER, Math.max(1, limit));
    }

    /** 知识库单条（不存在 → empty）。 */
    public java.util.Optional<KnowledgeEntry> findKnowledgeById(String id) {
        List<KnowledgeEntry> hits = jdbc.query("""
                SELECT id, period, trade_date, title, conclusion::text AS conclusion
                FROM reports
                WHERE id = ?
                """, KNOWLEDGE_MAPPER, id);
        return hits.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(hits.getFirst());
    }

    /** 写结构化结论（jsonb 原串；返回更新行数，0 = 报告不存在）。 */
    public int updateConclusion(String id, String conclusionJson) {
        return jdbc.update("""
                UPDATE reports SET conclusion = ?::jsonb, updated_at = now() WHERE id = ?
                """, conclusionJson, id);
    }

    /** 探针清理面（测试探针用后即删；返回删除行数）。 */
    public int deleteById(String id) {
        return jdbc.update("DELETE FROM reports WHERE id = ?", id);
    }

    // ─────────────────────────────────────────────── provenance 五元组序列化

    /** 五元组 → snake_case JSON 文本（null 字段落 JSON null，读回如实残缺）。 */
    static String provenanceJson(Provenance provenance) {
        ObjectNode node = JSON.createObjectNode();
        node.put("data_coverage", provenance.dataCoverage());
        node.put("confidence", provenance.confidence());
        node.put("generated_at", provenance.generatedAt() == null
                ? null : provenance.generatedAt().toString());
        node.put("model", provenance.model());
        node.put("risk_notice", provenance.riskNotice());
        node.put("methodology_hash", provenance.methodologyHash());
        return node.toString();
    }

    /** snake_case JSON 文本 → 五元组（缺字段/null 如实归 null，不补零）。 */
    static Provenance provenanceOf(String json) {
        if (json == null || json.isBlank()) {
            return new Provenance(null, null, null, null, null);
        }
        try {
            JsonNode node = JSON.readTree(json);
            if (node == null || !node.isObject()) {
                return new Provenance(null, null, null, null, null);
            }
            JsonNode coverage = node.get("data_coverage");
            JsonNode generatedAt = node.get("generated_at");
            return new Provenance(
                    coverage == null || !coverage.isNumber() ? null : coverage.asDouble(),
                    textOrNull(node.get("confidence")),
                    generatedAt == null || generatedAt.isNull() ? null
                            : Instant.parse(generatedAt.asText()),
                    textOrNull(node.get("model")),
                    textOrNull(node.get("risk_notice")),
                    textOrNull(node.get("methodology_hash")));
        } catch (Exception e) {
            // 脏写 provenance 不吞报：如实残缺面（五元组 fail-closed，渲染面标披露不完整）
            return new Provenance(null, null, null, null, null);
        }
    }

    private static String textOrNull(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asText();
    }

    // ─────────────────────────────────────────────── 行映射

    private static final RowMapper<Report> ROW_MAPPER = ReportRepository::mapRow;

    private static Report mapRow(ResultSet rs, int i) throws SQLException {
        LocalDate tradeDate = rs.getObject("trade_date", LocalDate.class);
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        return new Report(
                rs.getString("id"),
                rs.getString("period"),
                tradeDate,
                rs.getString("title"),
                rs.getString("content_html"),
                provenanceOf(rs.getString("provenance")),
                created == null ? null : OffsetDateTime.ofInstant(created.toInstant(), ZoneId.systemDefault()),
                updated == null ? null : OffsetDateTime.ofInstant(updated.toInstant(), ZoneId.systemDefault()));
    }
}
