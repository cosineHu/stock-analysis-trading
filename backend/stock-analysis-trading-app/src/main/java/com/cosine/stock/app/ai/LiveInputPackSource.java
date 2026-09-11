package com.cosine.stock.app.ai;

import com.cosine.stock.app.ai.expert.ExpertInputPack;
import com.cosine.stock.app.factor.HotnessDataExe;
import com.cosine.stock.app.monitor.AnomalyReasonExe;
import com.cosine.stock.app.realtime.executor.SnapshotFetcher;
import com.cosine.stock.app.screener.LadderOfficialExe;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.AnomalyReason;
import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.market.HotListRow;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.monitor.AlertRepository;
import com.cosine.stock.infrastructure.storage.screener.ScreenerRunRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 输入包真实数据接线（票 M5-04 ②；spec Q2 四专家数据面落位）：
 *
 * <ul>
 *   <li><b>technical</b>=行情快照（盘中轮询快照优先，缺料回退 enriched 末行派生）
 *       + enriched 末 5 日摘要行（{@link ParquetEnrichedRepository#readDaily}）；</li>
 *   <li><b>intel</b>=fuyao 情报包聚合文本：竞价风向（{@link LadderOfficialExe#auction}，
 *       窗口 09:15–09:30 外/无密钥如实缺失）+ 官方情绪池（涨停/炸板/天梯）+ 市场热榜
 *       （{@link HotnessDataExe} 热榜/妖股榜 Top5）。<b>隔夜外盘本仓无数据面</b>——
 *       盘前段如实「（缺失）」，不编造；</li>
 *   <li><b>risk</b>=M3 异动当日触发（alerts 表当日窗内记录，调度面借用首个 ACTIVE
 *       ADMIN 的用户域——PipelineJobRunner 同款借用先例）+ 异动解释层官方原因
 *       （§10.10：逐触发标的批量 fuyao anomaly-analysis-stock，官方解读原样追加，
 *       无原因/失败该行保持原样——零编造，见 {@link #riskTriggers}）；</li>
 *   <li><b>specialist</b>=M2 screener 当日运行快照（screener_runs 按日取，逐策略
 *       最新一条：命中数 + Top5 标的）。</li>
 * </ul>
 *
 * <p><b>降级语义</b>（spec Q3）：任一数据面失败/为空 → 该节「（缺失）」占位
 * （{@link ExpertInputPack} MISSING 口径），报告照常生成，覆盖率由专家意见如实下降。
 * 全程只读、零写副作用；单面异常互不传染（逐节 try/catch）。
 */
@Component
public class LiveInputPackSource implements ReportInputPackSource {

    private static final Logger log = LoggerFactory.getLogger(LiveInputPackSource.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 情报包各节截断护栏（证据链保全但防 prompt 失控放大）。 */
    private static final int HOT_TOP_N = 5;
    private static final int POOL_NAME_TOP_N = 5;
    private static final int ALERT_LINE_LIMIT = 20;
    private static final int SPECIALIST_SYMBOL_TOP_N = 5;
    private static final DateTimeFormatter ALERT_TIME =
            DateTimeFormatter.ofPattern("HH:mm").withZone(MarketSessions.CN_TZ);

    private final RealtimeProperties properties;
    private final SnapshotFetcher snapshots;
    private final ParquetEnrichedRepository enriched;
    private final LadderOfficialExe ladder;
    private final HotnessDataExe hotness;
    private final AlertRepository alerts;
    private final ScreenerRunRepository screenerRuns;
    private final UserRepository users;
    private final AnomalyReasonExe anomalyReasons;
    private final Clock clock;

    public LiveInputPackSource(RealtimeProperties properties, SnapshotFetcher snapshots,
                               ParquetEnrichedRepository enriched, LadderOfficialExe ladder,
                               HotnessDataExe hotness, AlertRepository alerts,
                               ScreenerRunRepository screenerRuns, UserRepository users,
                               AnomalyReasonExe anomalyReasons, Clock clock) {
        this.properties = properties;
        this.snapshots = snapshots;
        this.enriched = enriched;
        this.ladder = ladder;
        this.hotness = hotness;
        this.alerts = alerts;
        this.screenerRuns = screenerRuns;
        this.users = users;
        this.anomalyReasons = anomalyReasons;
        this.clock = clock;
    }

    /** 焦点标的 = 轮询池首选（系统级日报的单标的分析对象；DSA 单标的语境的工作台等价面）。 */
    @Override
    public Focus focus() {
        List<String> symbols = properties.getPoll().getSymbols();
        if (symbols == null || symbols.isEmpty()) {
            return Focus.of(null, null);
        }
        String code = symbols.get(0);
        return Focus.of(code, snapshot(code).map(SnapshotQuote::name).orElse(null));
    }

    @Override
    public Map<String, String> segments(String periodLabel, LocalDate tradeDate, Focus focus) {
        String code = focus == null ? null : focus.code();
        String name = focus == null ? null : focus.name();
        Map<String, String> out = new LinkedHashMap<>();
        out.put(AnalysisOrchestrateExe.EXPERT_TECHNICAL,
                ExpertInputPack.technical(code, name, toString(tradeDate), quoteOf(code), recentFiveDays(code)));
        out.put(AnalysisOrchestrateExe.EXPERT_INTEL,
                ExpertInputPack.intel(code, name, toString(tradeDate), intelText(code, tradeDate)));
        out.put(AnalysisOrchestrateExe.EXPERT_RISK,
                ExpertInputPack.risk(code, name, toString(tradeDate), riskTriggers(tradeDate)));
        out.put(AnalysisOrchestrateExe.EXPERT_SPECIALIST,
                ExpertInputPack.specialist(code, name, toString(tradeDate), specialistSignals(tradeDate)));
        return out;
    }

    // ---------------------------------------------------------------- 技术面

    /** 行情快照：盘中轮询快照优先；缺料回退 enriched 末行派生（turnover enriched 独有）。 */
    private ExpertInputPack.QuoteSnapshot quoteOf(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        Optional<SnapshotQuote> live = snapshot(code);
        List<ExpertInputPack.DailyBar> bars = recentFiveDays(code);
        if (live.isPresent()) {
            SnapshotQuote q = live.get();
            Double turnover = bars.isEmpty() ? null : bars.get(bars.size() - 1).turnoverRate();
            return new ExpertInputPack.QuoteSnapshot(q.open(), q.high(), q.low(), q.lastPrice(),
                    q.changePct(), turnover);
        }
        if (!bars.isEmpty()) {
            // 快照缺料 → enriched 末行派生：只有收盘/涨跌幅/换手（开高低如实缺失）
            ExpertInputPack.DailyBar last = bars.get(bars.size() - 1);
            return new ExpertInputPack.QuoteSnapshot(null, null, null,
                    last.close(), last.pctChange(), last.turnoverRate());
        }
        return null;   // 双面皆缺 → （缺失）占位（不补零、不造数）
    }

    private Optional<SnapshotQuote> snapshot(String code) {
        try {
            return snapshots.fetch(List.of(code)).stream()
                    .filter(q -> code.equals(q.symbol()))
                    .findFirst();
        } catch (RuntimeException e) {
            log.info("report input pack: live snapshot unavailable for {}: {}", code, e.getMessage());
            return Optional.empty();
        }
    }

    /** enriched 末 5 日（升序）；涨跌幅由相邻收盘派生（首行 null——不造数）。 */
    private List<ExpertInputPack.DailyBar> recentFiveDays(String code) {
        if (code == null || code.isBlank()) {
            return List.of();
        }
        try {
            List<EnrichedRow> rows = enriched.readDaily(code, 5);
            List<ExpertInputPack.DailyBar> bars = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                EnrichedRow row = rows.get(i);
                Double pct = null;
                if (i > 0 && rows.get(i - 1).close() != 0.0) {
                    pct = (row.close() - rows.get(i - 1).close()) / rows.get(i - 1).close() * 100.0;
                }
                bars.add(new ExpertInputPack.DailyBar(toString(row.date()), row.close(), pct, row.turnoverRate()));
            }
            return bars;
        } catch (RuntimeException e) {
            log.info("report input pack: enriched bars unavailable for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    // ---------------------------------------------------------------- 情报面

    /** 情报包聚合文本（竞价 + 官方情绪池 + 热榜；隔夜外盘无数据面如实缺失）。 */
    private String intelText(String code, LocalDate tradeDate) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 隔夜外盘\n- ").append(ExpertInputPack.MISSING).append("（本工作台暂无外盘数据面）\n");
        sb.append("### 集合竞价风向\n").append(auctionLine(code, tradeDate));
        sb.append("### 官方情绪池\n").append(poolsLine(tradeDate));
        sb.append("### 市场热榜\n").append(hotLines());
        return sb.toString();
    }

    private String auctionLine(String code, LocalDate tradeDate) {
        if (code == null || code.isBlank()) {
            return "- " + ExpertInputPack.MISSING + "（无焦点标的）\n";
        }
        try {
            return ladder.auction(tradeDate, List.of(code))
                    .flatMap(list -> list.stream()
                            .filter(q -> code.equals(q.thscode()))
                            .findFirst())
                    .map(this::auctionText)
                    .orElse("- " + ExpertInputPack.MISSING
                            + "（竞价窗口 09:15–09:30 外或数据未就绪）\n");
        } catch (RuntimeException e) {
            log.info("report input pack: auction unavailable for {}: {}", code, e.getMessage());
            return "- " + ExpertInputPack.MISSING + "（竞价取数失败）\n";
        }
    }

    private String auctionText(AuctionQuote q) {
        StringBuilder sb = new StringBuilder("- ").append(q.thscode());
        if (q.name() != null && !q.name().isBlank()) {
            sb.append("（").append(q.name().trim()).append("）");
        }
        sb.append("：竞价");
        sb.append(q.auctionPrice() == null ? ExpertInputPack.MISSING : q.auctionPrice());
        sb.append("，竞价涨跌幅 ").append(q.auctionPct() == null ? ExpertInputPack.MISSING : fmtSigned(q.auctionPct()));
        sb.append("，竞价量 ").append(q.auctionVolume() == null ? ExpertInputPack.MISSING : q.auctionVolume());
        sb.append("，未匹配量 ").append(q.auctionUnmatched() == null ? ExpertInputPack.MISSING : q.auctionUnmatched());
        sb.append('\n');
        return sb.toString();
    }

    private String poolsLine(LocalDate tradeDate) {
        try {
            return ladder.pools(tradeDate)
                    .map(pools -> {
                        if (!pools.hasPoolData()) {
                            return "- " + ExpertInputPack.MISSING + "（官方池当日无数据）\n";
                        }
                        StringBuilder sb = new StringBuilder();
                        sb.append("- 涨停池 ").append(pools.limitUps().size()).append(" 只");
                        appendNames(sb, pools.limitUps().stream().map(e -> e.name()).toList());
                        sb.append("；炸板池 ").append(pools.breaks().size()).append(" 只");
                        appendNames(sb, pools.breaks().stream().map(e -> e.name()).toList());
                        sb.append('\n');
                        if (pools.ladderBoards() != null && !pools.ladderBoards().isEmpty()) {
                            sb.append("- 连板天梯：");
                            pools.ladderBoards().forEach((board, count) ->
                                    sb.append(board).append("=").append(count).append(" "));
                            sb.append('\n');
                        }
                        return sb.toString();
                    })
                    .orElse("- " + ExpertInputPack.MISSING + "（官方池取数失败/无密钥）\n");
        } catch (RuntimeException e) {
            log.info("report input pack: official pools unavailable: {}", e.getMessage());
            return "- " + ExpertInputPack.MISSING + "（官方池取数失败）\n";
        }
    }

    /** 池条目名称截断展示（name 缺省跳过；全缺不追加括号段）。 */
    private void appendNames(StringBuilder sb, List<String> rawNames) {
        List<String> names = rawNames.stream()
                .filter(n -> n != null && !n.isBlank())
                .limit(POOL_NAME_TOP_N)
                .toList();
        if (!names.isEmpty()) {
            sb.append("（示例：").append(String.join("、", names)).append("）");
        }
    }

    private String hotLines() {
        try {
            long adminId = firstAdminId();
            if (adminId < 0) {
                return "- " + ExpertInputPack.MISSING + "（热榜取数失败/无密钥）\n";
            }
            StringBuilder sb = new StringBuilder();
            appendBoard(sb, adminId, HotnessDataExe.Board.HOT, "热榜");
            appendBoard(sb, adminId, HotnessDataExe.Board.SKYROCKET, "妖股榜");
            if (sb.length() == 0) {
                return "- " + ExpertInputPack.MISSING + "（热榜当日无数据）\n";
            }
            return sb.toString();
        } catch (RuntimeException e) {
            log.info("report input pack: hot list unavailable: {}", e.getMessage());
            return "- " + ExpertInputPack.MISSING + "（热榜取数失败）\n";
        }
    }

    private void appendBoard(StringBuilder sb, long adminId, HotnessDataExe.Board board, String label) {
        try {
            if (adminId < 0) {
                return;
            }
            Map<String, HotListRow> rows = hotness.refresh(adminId, board);
            if (rows == null || rows.isEmpty()) {
                return;
            }
            List<HotListRow> top = rows.values().stream()
                    .sorted(Comparator.comparing(r -> r.rank() == null ? Integer.MAX_VALUE : r.rank()))
                    .limit(HOT_TOP_N)
                    .toList();
            sb.append("- ").append(label).append(" Top").append(top.size()).append("：");
            for (HotListRow row : top) {
                sb.append(row.name() == null ? row.thscode() : row.name());
                if (row.rank() != null) {
                    sb.append("(#").append(row.rank()).append(")");
                }
                sb.append(" ");
            }
            sb.append('\n');
        } catch (RuntimeException e) {
            log.info("report input pack: {} unavailable: {}", label, e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 风险面 / 策略面

    /**
     * M3 异动当日触发（alerts 当日窗内；借用首个 ACTIVE ADMIN 用户域）+ 官方异动
     * 原因注入（§10.10 日报侧最小实现）：逐触发行解析标的 → 去重后一次批量取
     * fuyao 官方解读（本清单 {@value #ALERT_LINE_LIMIT} 行已远低于批量 50 上限），
     * 命中行原样追加「；异动原因：{官方解读}（{标签}）」+ 清单尾统一标注来源。
     * 零编造：无原因（上游未披露/未就绪/无密钥/失败）的行保持原样不追加、不
     * 降级清单本身；取数失败整段照常输出（reasonsOf 内部已降级，防御性 catch
     * 兜底——单面异常不传染，类注释降级语义）。
     */
    private List<String> riskTriggers(LocalDate tradeDate) {
        try {
            long adminId = firstAdminId();
            if (adminId < 0) {
                return List.of();
            }
            long cutoff = tradeDate.atStartOfDay(MarketSessions.CN_TZ).toInstant().toEpochMilli();
            List<AlertRepository.AlertRow> rows =
                    alerts.list(adminId, cutoff, ALERT_LINE_LIMIT, null, null);
            List<String> lines = new ArrayList<>();
            List<String> lineSymbols = new ArrayList<>();
            Set<String> distinct = new LinkedHashSet<>();
            for (AlertRepository.AlertRow row : rows) {
                lines.add(ALERT_TIME.format(Instant.ofEpochMilli(row.ts()).atZone(MarketSessions.CN_TZ))
                        + " [" + safe(row.type()) + "] 规则 " + safe(row.ruleId()));
                String symbol = symbolOf(row);
                lineSymbols.add(symbol);
                if (!symbol.isEmpty()) {
                    distinct.add(symbol);
                }
            }
            appendAnomalyReasons(lines, lineSymbols, distinct);
            return lines;
        } catch (RuntimeException e) {
            log.info("report input pack: day triggers unavailable: {}", e.getMessage());
            return List.of();
        }
    }

    /** 官方异动原因追加（尽力而为）：命中行追加解读+标签，尾行统一标注来源。 */
    private void appendAnomalyReasons(List<String> lines, List<String> lineSymbols,
                                      Set<String> distinctSymbols) {
        try {
            if (distinctSymbols.isEmpty()) {
                return;
            }
            Map<String, AnomalyReason> reasons = anomalyReasons.reasonsOf(List.copyOf(distinctSymbols));
            if (reasons.isEmpty()) {
                return;
            }
            boolean anyHit = false;
            for (int i = 0; i < lines.size(); i++) {
                AnomalyReason reason = reasons.get(lineSymbols.get(i));
                if (reason == null || reason.analysisContent() == null
                        || reason.analysisContent().isBlank()) {
                    continue;   // 无官方解读的行不追加（零编造）
                }
                lines.set(i, lines.get(i) + "；异动原因：" + reason.analysisContent()
                        + (reason.tagName() == null || reason.tagName().isBlank()
                                ? "" : "（" + reason.tagName() + "）"));
                anyHit = true;
            }
            if (anyHit) {
                lines.add("（异动原因来源：同花顺异动分析，官方解读原样）");
            }
        } catch (RuntimeException e) {
            log.info("report input pack: anomaly reasons unavailable: {}", e.getMessage());
        }
    }

    /** 告警 payload JSON 中的 symbol 键（脏写/异形 → 空串不参与异动原因查询）。 */
    private String symbolOf(AlertRepository.AlertRow row) {
        String payload = row.payloadJson();
        if (payload == null || payload.isBlank()) {
            return "";
        }
        try {
            JsonNode symbol = JSON.readTree(payload).get("symbol");
            return symbol == null || symbol.isNull() ? "" : symbol.asText("").trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** M2 screener 当日运行（逐策略最新一条：命中数 + Top 标的）。 */
    private List<String> specialistSignals(LocalDate tradeDate) {
        try {
            long adminId = firstAdminId();
            if (adminId < 0) {
                return List.of();
            }
            Map<String, ScreenerRunRepository.ScreenerRunRow> latest = new LinkedHashMap<>();
            for (ScreenerRunRepository.ScreenerRunRow row : screenerRuns.forDay(adminId, tradeDate)) {
                latest.put(row.strategyKey(), row);   // created_at ASC → 后到者胜（最新）
            }
            List<String> lines = new ArrayList<>();
            for (ScreenerRunRepository.ScreenerRunRow row : latest.values()) {
                StringBuilder sb = new StringBuilder(row.strategyKey())
                        .append("：命中 ").append(row.rowCount()).append(" 只");
                String symbols = topSymbols(row.snapshotJson());
                if (!symbols.isEmpty()) {
                    sb.append("（").append(symbols).append("）");
                }
                lines.add(sb.toString());
            }
            return lines;
        } catch (RuntimeException e) {
            log.info("report input pack: screener runs unavailable: {}", e.getMessage());
            return List.of();
        }
    }

    /** 运行快照 JSON 里的 Top 标的（shape.rows[].symbol；脏写/异形 → 空串不展示）。 */
    private String topSymbols(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return "";
        }
        try {
            JsonNode rows = JSON.readTree(snapshotJson).get("rows");
            if (rows == null || !rows.isArray()) {
                return "";
            }
            List<String> symbols = new ArrayList<>();
            for (JsonNode row : rows) {
                JsonNode symbol = row.get("symbol");
                if (symbol != null && !symbol.isNull() && !symbol.asText().isBlank()) {
                    symbols.add(symbol.asText());
                }
                if (symbols.size() >= SPECIALIST_SYMBOL_TOP_N) {
                    break;
                }
            }
            return String.join("、", symbols);
        } catch (Exception e) {
            return "";   // 脏写/异形快照：不展示标的明细（不中断情报面）
        }
    }

    // ---------------------------------------------------------------- 公共小件

    /** 调度面借用首个 ACTIVE ADMIN（PipelineJobRunner 同款先例；无 → -1 表示缺席）。 */
    private long firstAdminId() {
        return users.findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE").stream()
                .filter(u -> u.getId() != null)
                .findFirst()
                .map(UserEntity::getId)
                .orElse(-1L);
    }

    private static String toString(LocalDate date) {
        return date == null ? null : date.toString();
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? ExpertInputPack.MISSING : value.trim();
    }

    private static String fmtSigned(double value) {
        return String.format("%+.2f%%", value);
    }
}
