package com.cosine.stock.app.ai.analyze;

import com.cosine.stock.app.ai.AiStreamPump;
import com.cosine.stock.app.kline.executor.KlineDailyQryExe;
import com.cosine.stock.app.market.executor.BoardFlowQryExe;
import com.cosine.stock.app.market.executor.IndexMinuteQryExe;
import com.cosine.stock.app.market.executor.IndexQuoteQryExe;
import com.cosine.stock.app.market.executor.RpsRotationExe;
import com.cosine.stock.app.paper.PaperAccountStore;
import com.cosine.stock.app.paper.PaperLedger;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.PriceLevels;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.rps.RpsSignals;
import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import com.cosine.stock.infrastructure.storage.financial.FinancialTableStore;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * AI 按需分析执行器（票02/03；上游 financial_analyzer / stock_analyzer /
 * market_recap 三流统一）：
 *
 * <ul>
 *   <li><b>流协议</b>：meta → delta* → done | error（error 终态）；
 *       AI 未配置 → error 事件（上游 RuntimeError 同文案），永不 4xx；</li>
 *   <li><b>个股上下文</b>：KlineDailyQryExe 90 日全指标行（列投影对齐上游
 *       _KLINE_KEEP_COLS 族）+ PriceLevels 11 组 + 财务 Free 文案（本仓财务
 *       目录恒空）+ paper 持仓段（上游同注入）；</li>
 *   <li><b>财务上下文</b>：FinancialTableStore 5 表 4 期；空 → error 事件
 *       （上游同文案同行为）；</li>
 *   <li><b>复盘上下文</b>：指数报价段（有面）；涨跌家数/情绪无面 → 段落
 *       省略（prompt「数据不支持直言」兜底），emotion null 不造数。</li>
 * </ul>
 */
@Component
public class AiAnalyzeExe {

    private static final Logger log = LoggerFactory.getLogger(AiAnalyzeExe.class);
    private static final int KLINE_WINDOW = 90;
    private static final int FIN_MAX_PERIODS = 4;

    private final Model model;
    private final KlineDailyQryExe klineQry;
    private final ParquetEnrichedRepository enriched;
    private final FinancialTableStore financials;
    private final PaperAccountStore paperAccounts;
    private final PaperLedger paperLedger;
    private final IndexQuoteQryExe indexQuotes;
    private final RpsRotationExe rpsRotation;
    private final com.cosine.stock.infrastructure.provider.tencent.TencentClient tencent;
    private final com.cosine.stock.app.event.EventCalendarQryExe eventCalendar;
    private final IndexMinuteQryExe indexMinute;
    private final BoardFlowQryExe boardFlow;
    private final com.cosine.stock.app.market.executor.FuturesViewExe futuresView;

    public AiAnalyzeExe(Model model, KlineDailyQryExe klineQry,
                        ParquetEnrichedRepository enriched, FinancialTableStore financials,
                        PaperAccountStore paperAccounts, PaperLedger paperLedger,
                        IndexQuoteQryExe indexQuotes,
                        RpsRotationExe rpsRotation,
                        com.cosine.stock.infrastructure.provider.tencent.TencentClient tencent,
                        com.cosine.stock.app.event.EventCalendarQryExe eventCalendar,
                        IndexMinuteQryExe indexMinute, BoardFlowQryExe boardFlow,
                        com.cosine.stock.app.market.executor.FuturesViewExe futuresView) {
        this.model = model;
        this.klineQry = klineQry;
        this.enriched = enriched;
        this.financials = financials;
        this.paperAccounts = paperAccounts;
        this.paperLedger = paperLedger;
        this.indexQuotes = indexQuotes;
        this.rpsRotation = rpsRotation;
        this.tencent = tencent;
        this.eventCalendar = eventCalendar;
        this.indexMinute = indexMinute;
        this.boardFlow = boardFlow;
        this.futuresView = futuresView;
    }

    // ── 财务分析 ──

    public void streamFinancialAnalysis(String symbol, String focus, Consumer<String> out) {
        Map<String, List<Map<String, Object>>> fins = financials.latestBySymbol(symbol, FIN_MAX_PERIODS);
        boolean any = fins.values().stream().anyMatch(v -> !v.isEmpty());
        if (!any) {
            emit(out, AiAnalyzeEvents.error("标的 " + symbol + " 暂无任何财务数据,请先同步财务表"));
            return;
        }
        int periods = fins.values().stream().mapToInt(List::size).sum();
        emit(out, AiAnalyzeEvents.metaFinancial(symbol, summarizeFinancials(fins), periods));
        String userPrompt = financialUserPrompt(fins, symbol, focus);
        runStream(systemPrompt("financial"), userPrompt, 0.4, out);
    }

    // ── 个股分析 ──

    public void streamStockAnalysis(String symbol, String focus, Consumer<String> out) {
        var kline = klineQry.query(symbol, KLINE_WINDOW);
        if (kline.rows().isEmpty()) {
            emit(out, AiAnalyzeEvents.error("标的 " + symbol + " 暂无日 K 数据,请先同步"));
            return;
        }
        List<Map<String, Object>> klineTail = projectKline(kline.rows());
        var levelsResult = computeLevels(symbol);
        Map<String, Object> levels = levelsResult != null
                ? new LinkedHashMap<>(levelsResult.levels()) : new LinkedHashMap<>();
        Double close = levelsResult != null ? levelsResult.close() : null;
        String summary = levelsResult != null ? levelsResult.summary() : "";
        emit(out, AiAnalyzeEvents.metaStock(symbol, summary, levels, close));

        StringBuilder prompt = new StringBuilder();
        prompt.append("标的标准代码: ").append(symbol).append('\n');
        prompt.append("关键价位概览: ").append(summary).append("\n\n");
        prompt.append("以下是该标的最近日 K 数据(JSON,含 OHLCV 与已计算的技术指标。")
                .append("最近 ").append(KLINE_WINDOW).append(" 个交易日,升序):\n```json\n")
                .append(toJson(klineTail)).append("\n```\n");
        // 本仓财务面恒空 → Free 文案段（上游无数据分支逐字）
        prompt.append("\n(该标的暂无财务数据:当前为 Free 模式或尚未同步财务报表。")
                .append("请按系统提示词第 4 节的说明,在基本面/财务面维度给出\"接入中\"的友好提示,不要编造数据。)");
        String focusInstruction = AiFocusBuilder.build(focus, "个股分析报告");
        if (!focusInstruction.isEmpty()) {
            prompt.append('\n').append(focusInstruction);
        }
        String paperPart = paperPositionPart(symbol);
        if (!paperPart.isEmpty()) {
            prompt.append('\n').append(paperPart);
        }
        runStream(systemPrompt("stock"), prompt.toString(), 0.5, out);
    }

    // ── 复盘分析 ──

    public void streamRecapAnalysis(String asOfRaw, String focus, Consumer<String> out) {
        String asOf = asOfRaw;
        if (asOf == null || asOf.isBlank()) {
            LocalDate latest = enriched.latestPartitionDate();
            // M60（M52 同款口径）：UTC 容器北京交易日 00:00–08:00 LocalDate.now() 差一天
            asOf = latest == null ? MarketSessions.cnToday().toString() : latest.toString();
        }
        try {
            LocalDate.parse(asOf);
        } catch (Exception e) {
            emit(out, AiAnalyzeEvents.error("as_of 格式应为 YYYY-MM-DD,收到: " + asOfRaw));
            return;
        }
        String indicesSection = indicesSection(asOf);
        if (indicesSection.isEmpty()) {
            emit(out, AiAnalyzeEvents.error("暂无市场数据,请先在「数据」页同步日 K 与指数后再复盘"));
            return;
        }
        StringBuilder summary = new StringBuilder("三大指数数据在位;涨跌家数/情绪/板块面本部署无数据段");
        emit(out, AiAnalyzeEvents.metaRecap(asOf, null, null, summary.toString()));

        StringBuilder prompt = new StringBuilder();
        prompt.append("复盘日期: ").append(asOf).append('\n');
        prompt.append(indicesSection);
        prompt.append("\n(涨跌家数、涨停梯队、板块排名、市场情绪等维度本部署暂无数据;"
                + "数据不支持时直言无法判断,不要编造数字。)\n");
        String focusInstruction = AiFocusBuilder.build(focus, "复盘报告");
        if (!focusInstruction.isEmpty()) {
            prompt.append('\n').append(focusInstruction);
        }
        runStream(systemPrompt("recap"), prompt.toString(), 0.5, out);
    }

    // ── 盘前简报（M74；投资科学盘前日报吸收件——隔夜外盘+昨日 A 股+今日窗口）──

    /**
     * 盘前简报流：隔夜外盘（腾讯美股指数，M74 数据源）+ 上一交易日 A 股指数段
     * （复用 recap 段）+ 今日披露窗口（事件日历现算）→ prompt → LLM 流。
     * 外盘不可得 → error 事件 fail-closed（盘前简报无外盘段即无意义，不硬编）；
     * A 股段/事件段缺失时段落省略（「数据不支持直言」兜底），永不造数。
     */
    public void streamPremarketAnalysis(String focus, Consumer<String> out) {
        List<com.cosine.stock.infrastructure.provider.tencent.TencentClient.OverseasIndex>
                overseas = tencent.overseasQuotes();
        if (overseas == null || overseas.isEmpty()) {
            emit(out, AiAnalyzeEvents.error("隔夜外盘行情暂不可用,请稍后重试"));
            return;
        }
        LocalDate asOf = MarketSessions.cnToday();
        emit(out, AiAnalyzeEvents.metaRecap(asOf.toString(), null, null, overseasSummary(overseas)));

        StringBuilder prompt = new StringBuilder();
        prompt.append("# 盘前简报数据 (交易日: ").append(asOf).append(")\n\n");
        prompt.append("## 隔夜外盘 (美股三大指数)\n");
        for (var q : overseas) {
            prompt.append(q.name()).append(": 收盘 ").append(q.price());
            if (q.changePct() != null) {
                prompt.append(", 涨跌幅 ").append(q.changePct()).append('%');
            }
            if (q.quotedAt() != null && !q.quotedAt().isBlank()) {
                prompt.append(" (行情时间 ").append(q.quotedAt()).append(')');
            }
            prompt.append('\n');
        }
        // parquet 读取偶发 hadoop Shell 初始化炸（补记一百三十同族间歇）——
        // 指数段缺失只省略段落，不炸整条流（meta 已发出后 emitter 破损会让
        // 客户端拿到 500 错误体而非 NDJSON error 事件）
        String indices = "";
        try {
            indices = indicesSection(latestTradeDate().toString());
        } catch (Exception e) {
            log.warn("premarket indices failed: {}", SafeEcho.sanitize(e.toString()));
        }
        if (!indices.isEmpty()) {
            prompt.append("\n## 上一交易日 A 股指数\n").append(indices);
        }
        String events = todayEventsSection(asOf);
        if (!events.isEmpty()) {
            prompt.append('\n').append(events);
        }
        prompt.append("\n(数据缺失的维度直言无法判断,不要编造数字;"
                + "隔夜外盘时间戳可能为上一交易日收盘,以行情时间为准。)\n");
        String focusInstruction = AiFocusBuilder.build(focus, "盘前简报");
        if (!focusInstruction.isEmpty()) {
            prompt.append('\n').append(focusInstruction);
        }
        runStream(systemPrompt("premarket"), prompt.toString(), 0.5, out);
    }

    private String overseasSummary(List<com.cosine.stock.infrastructure.provider.tencent.TencentClient.OverseasIndex> rows) {
        StringBuilder sb = new StringBuilder();
        for (var q : rows) {
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(q.name());
            if (q.changePct() != null) {
                sb.append(' ').append(q.changePct() > 0 ? '+' : "").append(q.changePct()).append('%');
            }
        }
        return sb.toString();
    }

    /** 上一交易日（enriched 最新分区；空 → 北京今天——盘前语境下回退如实）。 */
    private LocalDate latestTradeDate() {
        LocalDate latest = enriched.latestPartitionDate();
        return latest != null ? latest : MarketSessions.cnToday();
    }

    /** 今日命中的披露窗口段（事件日历规则现算；无 → ""，段落省略）。 */
    private String todayEventsSection(LocalDate today) {
        try {
            var view = eventCalendar.calendar(today, today);
            if (view.events().isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder("## 今日事件窗口\n");
            for (var e : view.events()) {
                sb.append("- ").append(e.title());
                if (e.note() != null && !e.note().isBlank()) {
                    sb.append("（").append(e.note()).append('）');
                }
                sb.append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("premarket events failed: {}", SafeEcho.sanitize(e.toString()));
            return "";
        }
    }

    // ── 午盘简报（M76；M74 盘前同族——盘中指数+板块资金流+今日窗口）──

    /** 午盘指数统计行（由分钟会话现算；null=上游缺失不补零，ADR-0003；M80 起助手工具复用）。 */
    public record MiddayIndexStats(String name, Double last, Double preClose, Double changePct,
                                   Double open, Double high, Double low, Double amount,
                                   String asOfTime) {}

    /**
     * 分钟会话 → 午盘指数统计（纯函数；last=末根收盘，涨跌幅相对昨收）。
     * 东财 klt=1 全 OHLCV+额；腾讯分时仅 close——open/high/low/amount 如实
     * null（不造数）。末根无收盘 → null（会话无可用行情）。
     */
    public static MiddayIndexStats middayStatsOf(String name, EastmoneyClient.MinuteSeries s) {
        List<EastmoneyClient.MinuteBar> bars = s.bars();
        if (bars == null || bars.isEmpty()) {
            return null;
        }
        EastmoneyClient.MinuteBar tail = bars.get(bars.size() - 1);
        Double last = tail.close();
        if (last == null) {
            return null;
        }
        Double changePct = s.preClose() != null && s.preClose() != 0
                ? (last - s.preClose()) / s.preClose() * 100 : null;
        Double open = null;
        Double high = null;
        Double low = null;
        double amount = 0;
        boolean anyAmount = false;
        for (EastmoneyClient.MinuteBar b : bars) {
            if (b.open() != null && open == null) {
                open = b.open();
            }
            if (b.high() != null) {
                high = high == null ? b.high() : Math.max(high, b.high());
            }
            if (b.low() != null) {
                low = low == null ? b.low() : Math.min(low, b.low());
            }
            if (b.amount() != null) {
                amount += b.amount();
                anyAmount = true;
            }
        }
        return new MiddayIndexStats(name, last, s.preClose(), changePct, open, high, low,
                anyAmount ? amount : null, tail.datetime());
    }

    /**
     * 午盘简报流：A 股指数盘中行情（分钟会话现算——东财 klt=1 主源 + 腾讯
     * 分时兜底，{@link IndexMinuteQryExe} last-good 平滑）+ 板块资金流两侧
     * （净流入/净流出 Top5）+ 今日披露窗口 + 隔夜外盘（午间背景参照）→
     * prompt → LLM 流。三大指数今日会话全部不可得 → error 事件 fail-closed
     * （午盘简报无盘中面即无意义，不硬编）；其余段缺失时段落省略
     * （「数据不支持直言」兜底），永不造数。
     */
    public void streamMiddayAnalysis(String focus, Consumer<String> out) {
        LocalDate today = MarketSessions.cnToday();
        List<MiddayIndexStats> stats = new ArrayList<>();
        String asOfTime = null;
        for (String symbol : List.of("000001.SH", "399001.SZ", "399006.SZ")) {
            try {
                IndexMinuteQryExe.Session sess = indexMinute.latestSession(symbol);
                if (sess == null || sess.series() == null
                        || !today.toString().equals(sess.series().date())) {
                    continue;   // 会话日≠今天（盘前/节假日）→ 本指数无今日盘中面
                }
                MiddayIndexStats s = middayStatsOf(
                        IndexQuoteQryExe.CORE_INDEX_NAMES.getOrDefault(symbol, symbol),
                        sess.series());
                if (s != null) {
                    stats.add(s);
                    asOfTime = s.asOfTime();
                }
            } catch (Exception e) {
                log.warn("midday index {} failed: {}", symbol,
                        SafeEcho.sanitize(e.toString()));
            }
        }
        if (stats.isEmpty()) {
            emit(out, AiAnalyzeEvents.error("今日盘中行情暂不可用,午盘简报需交易时段数据,请稍后重试"));
            return;
        }
        emit(out, AiAnalyzeEvents.metaRecap(today.toString(), null, null, middaySummary(stats)));

        StringBuilder prompt = new StringBuilder();
        prompt.append("# 午盘简报数据 (交易日: ").append(today).append(")\n\n");
        prompt.append("## A 股指数盘中行情 (数据截至 ").append(asOfTime).append(")\n");
        for (MiddayIndexStats s : stats) {
            // M100：last 为 null 时不写「最新 null」（会让 LLM 误读成数据缺失的
            // 怪值）；改为明说「最新点位不可得」，涨跌幅等其余字段照常按有则写。
            prompt.append(s.name()).append(": ");
            if (s.last() != null) {
                prompt.append("最新 ").append(s.last());
            } else {
                prompt.append("最新点位不可得");
            }
            if (s.changePct() != null) {
                prompt.append(String.format(", 涨跌幅 %+.2f%%", s.changePct()));
            } else if (s.preClose() == null) {
                prompt.append("（无昨收基准，涨跌幅不可得）");
            }
            if (s.open() != null) {
                prompt.append(", 开盘 ").append(s.open());
            }
            if (s.high() != null) {
                prompt.append(", 最高 ").append(s.high());
            }
            if (s.low() != null) {
                prompt.append(", 最低 ").append(s.low());
            }
            if (s.amount() != null) {
                prompt.append(String.format(", 累计成交额 %.0f亿", s.amount() / 1e8));
            }
            prompt.append('\n');
        }
        String boards = middayBoardSection();
        if (!boards.isEmpty()) {
            prompt.append('\n').append(boards);
        }
        String events = todayEventsSection(today);
        if (!events.isEmpty()) {
            prompt.append('\n').append(events);
        }
        // parquet 读取偶发 hadoop Shell 初始化炸（补记一百三十同族间歇）——
        // 各段失败只省略段落，不炸整条流（meta 已发出后 emitter 破损会让
        // 客户端拿到 500 错误体而非 NDJSON error 事件）
        try {
            var overseas = tencent.overseasQuotes();
            if (overseas != null && !overseas.isEmpty()) {
                prompt.append("\n## 隔夜外盘 (美股三大指数,昨夜收盘)\n");
                for (var q : overseas) {
                    prompt.append(q.name()).append(": 收盘 ").append(q.price());
                    if (q.changePct() != null) {
                        prompt.append(", 涨跌幅 ").append(q.changePct()).append('%');
                    }
                    prompt.append('\n');
                }
            }
        } catch (Exception e) {
            log.warn("midday overseas failed: {}", SafeEcho.sanitize(e.toString()));
        }
        // M85：基差段（M82/M83 数据面——盘中期货视角；defensive 同各段口径）
        try {
            Map<String, Object> brief = futuresView.ifBrief();
            if (Boolean.TRUE.equals(brief.get("available"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> ifm = (Map<String, Object>) brief.get("if");
                @SuppressWarnings("unchecked")
                Map<String, Object> csi = (Map<String, Object>) brief.get("csi300");
                @SuppressWarnings("unchecked")
                Map<String, Object> basis = (Map<String, Object>) brief.get("basis");
                prompt.append("\n## 股指期货基差\n");
                prompt.append("IF主力合约: ").append(ifm.get("price")).append(" (")
                        .append(ifm.get("change_pct")).append("%)");
                if (ifm.get("volume") != null) {
                    prompt.append(", 成交量 ").append(ifm.get("volume")).append(" 手");
                }
                if (ifm.get("amount_yi") != null) {
                    prompt.append(", 成交额 ").append(String.format("%.0f亿", (Double) ifm.get("amount_yi")));
                }
                prompt.append('\n');
                prompt.append("沪深300: ").append(csi.get("price")).append(" (")
                        .append(csi.get("change_pct")).append("%)\n");
                prompt.append("期现基差: ").append(basis.get("points")).append(" 点 (")
                        .append(basis.get("pct")).append("%, ").append(basis.get("state")).append(")\n");
                Object pctMap = brief.get("basis_percentile");
                if (pctMap instanceof Map<?, ?> pm && !pm.isEmpty()) {
                    StringBuilder line = new StringBuilder("基差分位: ");
                    for (Map.Entry<?, ?> e2 : pm.entrySet()) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> row = (Map<String, Object>) e2.getValue();
                        line.append("T").append(String.valueOf(e2.getKey()).substring(1)).append(' ')
                                .append(row.get("pct")).append("% · ");
                    }
                    prompt.append(line.substring(0, line.length() - 3))
                            .append(" (近4/10期同窗比较, 0=最贴水)\n");
                }
            }
        } catch (Exception e) {
            log.warn("midday basis failed: {}", SafeEcho.sanitize(e.toString()));
        }
        prompt.append("\n(数据缺失的维度直言无法判断,不要编造数字;"
                + "涨跌幅均相对昨日收盘;行情时间以输入为准。)\n");
        String focusInstruction = AiFocusBuilder.build(focus, "午盘简报");
        if (!focusInstruction.isEmpty()) {
            prompt.append('\n').append(focusInstruction);
        }
        runStream(systemPrompt("midday"), prompt.toString(), 0.5, out);
    }

    /** meta.summary 指数速览行（"上证指数 +0.45% · …"，涨跌幅缺失如实 —）。 */
    private String middaySummary(List<MiddayIndexStats> stats) {
        StringBuilder sb = new StringBuilder();
        for (MiddayIndexStats s : stats) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(s.name()).append(' ');
            // 有涨跌幅就报涨跌幅（信息密度最高）；否则报最新点位——缺昨收
            // （腾讯源分时无基准线，AGENTS.md 已记）时 changePct 为 null，但 last
            // 仍在，只显示「—」等于把已知的点位也丢了（M100 午盘复证实测：东财
            // 断连回落腾讯后三个指数全显示「—」，其实点位是有的）。
            if (s.changePct() != null) {
                sb.append(String.format("%+.2f%%", s.changePct()));
            } else if (s.last() != null) {
                sb.append(String.format("%.2f（无昨收基准）", s.last()));
            } else {
                sb.append("—");
            }
        }
        return sb.toString();
    }

    /** 板块资金流段（净流入/净流出两侧 Top5，符号过滤防"流出靠前"值为正的矛盾；两侧皆空 → ""）。 */
    private String middayBoardSection() {
        try {
            StringBuilder sb = new StringBuilder();
            for (String tag : List.of("industry", "concept")) {
                String label = "industry".equals(tag) ? "行业" : "概念";
                appendBoardSide(sb, label + "主力净流入 Top", boardFlow.rank(tag, 5), true);
                appendBoardSide(sb, label + "主力净流出 Top", boardFlow.rankLeast(tag, 5), false);
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("midday board flow failed: {}", SafeEcho.sanitize(e.toString()));
            return "";
        }
    }

    private void appendBoardSide(StringBuilder sb, String title,
                                 List<EastmoneyClient.BoardFlow> rows, boolean positive) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        boolean any = false;
        for (EastmoneyClient.BoardFlow r : rows) {
            if (r.mainNet() == null || (positive ? r.mainNet() <= 0 : r.mainNet() >= 0)) {
                continue;   // 符号不符（如普涨日升序首行仍为正）→ 不硬标流出
            }
            if (!any) {
                sb.append("### ").append(title).append('\n');
                any = true;
            }
            sb.append("- ").append(r.name());
            if (r.changePct() != null) {
                sb.append(String.format(" 涨跌幅 %+.2f%%", r.changePct()));
            }
            sb.append(String.format(" 主力净流入 %+.2f亿", r.mainNet() / 1e8));
            if (r.mainNetRatio() != null) {
                sb.append(String.format(" 占比 %.1f%%", r.mainNetRatio()));
            }
            sb.append('\n');
        }
    }

    // ── 维度轮动分析（RPS-501；上游 concept_rotation_analyzer 直移）──

    /**
     * AI 维度轮动分析：轮动矩阵（{@link RpsRotationExe}）→ 五族信号预计算
     * （{@link RpsSignals}）→ prompt 块 → LLM 流。矩阵空 → error 事件
     * （上游同文案：数据未获取属正常态）；大盘背景段失败降级为省略。
     */
    @SuppressWarnings("unchecked")
    public void streamRotationAnalysis(Integer days, String kind, Integer level,
                                       String focus, Consumer<String> out) {
        String dim = "industry".equals(kind) ? "行业" : "概念";
        String page = "industry".equals(kind) ? "行业分析" : "概念分析";
        Map<String, Object> rotation = rpsRotation.rotation(days, kind, level);
        List<String> dates = (List<String>) rotation.get("dates");
        Map<String, List<RpsSignals.Cell>> columns =
                (Map<String, List<RpsSignals.Cell>>) rotation.get("columns");
        if (dates == null || dates.isEmpty() || columns == null || columns.isEmpty()) {
            emit(out, AiAnalyzeEvents.error("暂无" + dim + "轮动数据,请先在「" + page
                    + "」页获取" + dim + "数据源"));
            return;
        }
        int window = dates.size();
        RpsSignals.Families signals = RpsSignals.compute(dates, columns);

        List<String> leaders = signals.persistentLeaders().stream()
                .map(RpsSignals.SignalItem::name).limit(3).toList();
        String summary = "主线: " + (leaders.isEmpty() ? "暂无明确主线" : String.join("、", leaders))
                + " | 新晋 " + signals.rising().size()
                + " | 退潮 " + signals.fading().size();
        emit(out, AiAnalyzeEvents.metaRotation(window, summary));

        String userPrompt = rotationUserPrompt(signals, window, dates, focus, dim);
        runStream(systemPrompt("rotation")
                .replace("概念", dim), userPrompt, 0.5, out);
    }

    /** 上游 _build_user_prompt 直移：大盘背景 + 五族信号块 + focus。 */
    private String rotationUserPrompt(RpsSignals.Families signals, int days,
                                      List<String> dates, String focus, String dim) {
        List<String> datesAsc = new ArrayList<>(dates);
        Collections.reverse(datesAsc);
        String dateRange = datesAsc.isEmpty() ? "—"
                : datesAsc.get(0) + " ~ " + datesAsc.get(datesAsc.size() - 1);

        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(dim).append("涨幅轮动数据 (最近 ").append(days)
                .append(" 个交易日: ").append(dateRange).append(")\n\n");
        sb.append("## 大盘背景\n").append(indicesSection(
                MarketSessions.cnToday().toString())).append("\n");
        sb.append("(涨跌家数、情绪、涨停数等维度本部署无数据段;数据不支持时直言无法判断,不要编造数字。)\n\n");
        sb.append("## 轮动信号 (排名时间方向: 左→右 = 旧→新, 排名越小越强)\n\n");
        sb.append(signalBlock("🎯 主线 (连续霸榜)", signals.persistentLeaders())).append("\n\n");
        sb.append(signalBlock("🆕 新晋强势 (排名跃升)", signals.rising())).append("\n\n");
        sb.append(signalBlock("📉 退潮预警 (高位滑落)", signals.fading())).append("\n\n");
        sb.append(signalBlock("🏛️ 机构特征 (排名稳定)", signals.institutional())).append("\n\n");
        sb.append(signalBlock("🎰 游资特征 (排名波动大)", signals.hotMoney()));
        String focusInstruction = AiFocusBuilder.build(focus, dim + "轮动分析报告");
        if (!focusInstruction.isEmpty()) {
            sb.append("\n\n").append(focusInstruction);
        }
        return sb.toString();
    }

    /** 上游 _build_signal_block 直移：紧凑信号行（缺失日排名转 "—"）。 */
    private String signalBlock(String title, List<RpsSignals.SignalItem> items) {
        if (items.isEmpty()) {
            return "### " + title + "\n(本类无明显信号)";
        }
        StringBuilder sb = new StringBuilder("### " + title + "\n");
        for (RpsSignals.SignalItem item : items) {
            List<String> rankStrs = new ArrayList<>();
            for (int r : item.ranks()) {
                rankStrs.add(r >= RpsSignals.MISSING_RANK ? "—" : String.valueOf(r));
            }
            double avgPct = item.pcts().isEmpty() ? 0
                    : item.pcts().stream().mapToDouble(Double::doubleValue).average().orElse(0);
            sb.append("- ").append(item.name()).append(": 排名 ")
                    .append(String.join("→", rankStrs))
                    .append(" | 均排名 ").append(item.avgRank())
                    .append(" | 排名波动σ ").append(item.rankStd())
                    .append(" | 区间均涨 ").append(String.format("%.2f%%", avgPct * 100))
                    .append("\n");
        }
        return sb.toString();
    }

    void runStream(String systemPrompt, String userPrompt, double temperature, Consumer<String> out) {
        List<Msg> messages = List.of(
                new SystemMessage(systemPrompt),
                new UserMessage(userPrompt));
        StringBuilder text = new StringBuilder();
        try {
            // M146：逐 chunk 消费（真流式）——此前 collectList().block 把整轮生成
            // 缓冲后才回放，SSE 首字要等全文生成完（接口承诺增量、实现批达）
            AiStreamPump.pump(model.stream(messages, null, null), Duration.ofMinutes(3),
                    response -> {
                        if (response.getContent() == null) {
                            return;
                        }
                        for (ContentBlock block : response.getContent()) {
                            if (block instanceof TextBlock t && t.getText() != null
                                    && !t.getText().isEmpty()) {
                                text.append(t.getText());
                                emit(out, AiAnalyzeEvents.delta(t.getText()));
                            }
                        }
                    });
        } catch (Exception e) {
            emit(out, AiAnalyzeEvents.error("AI 分析失败: "
                    + SafeEcho.sanitize(e.getMessage() == null
                    ? e.toString() : e.getMessage())));
            return;
        }
        if (text.isEmpty()) {
            emit(out, AiAnalyzeEvents.error("AI 未返回正文(输出被截断), 请重试"));
            return;
        }
        emit(out, AiAnalyzeEvents.done());
    }

    // ── 上下文组装 helpers ──

    /** 上游 _KLINE_KEEP_COLS 列族投影（本仓指标集对偶，null 保留不补零）。 */
    private List<Map<String, Object>> projectKline(List<KlineDailyQryExe.Row> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var row : rows) {
            KlineRow k = row.kline();
            TrendBasicIndicators t = row.trend();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("date", k.date().toString());
            item.put("open", k.open());
            item.put("high", k.high());
            item.put("low", k.low());
            item.put("close", k.close());
            item.put("volume", k.volume());
            item.put("change_pct", t != null ? t.changePct() : null);
            item.put("ma5", t != null ? t.ma5() : null);
            item.put("ma10", t != null ? t.ma10() : null);
            item.put("ma20", t != null ? t.ma20() : null);
            item.put("ma60", t != null ? t.ma60() : null);
            item.put("vol_ratio_5d", t != null ? t.volRatio5d() : null);
            var osc = row.oscillator();
            item.put("macd_dif", osc != null ? osc.macdDif() : null);
            item.put("macd_dea", osc != null ? osc.macdDea() : null);
            item.put("macd_hist", osc != null ? osc.macdHist() : null);
            item.put("kdj_k", osc != null ? osc.kdjK() : null);
            item.put("kdj_d", osc != null ? osc.kdjD() : null);
            item.put("kdj_j", osc != null ? osc.kdjJ() : null);
            item.put("rsi_6", osc != null ? osc.rsi6() : null);
            item.put("rsi_14", osc != null ? osc.rsi14() : null);
            item.put("rsi_24", osc != null ? osc.rsi24() : null);
            item.put("boll_upper", osc != null ? osc.bollUpper() : null);
            item.put("boll_lower", osc != null ? osc.bollLower() : null);
            item.put("atr_14", osc != null ? osc.atr14() : null);
            out.add(item);
        }
        return out;
    }

    private PriceLevels.Result computeLevels(String symbol) {
        try {
            List<EnrichedRow> rows = enriched.readDaily(symbol, KLINE_WINDOW);
            if (rows.isEmpty()) {
                return null;
            }
            return PriceLevels.compute(rows);
        } catch (Exception e) {
            log.warn("levels compute failed {}: {}",
                    symbol, SafeEcho.sanitize(e.toString()));
            return null;
        }
    }

    /** paper 持仓段（上游 _paper_position_part 同语义：有持仓才注入）。 */
    private String paperPositionPart(String symbol) {
        try {
            StringBuilder sb = new StringBuilder();
            for (Long userId : paperAccounts.listUserIds()) {
                for (String accountId : paperAccounts.listAccountIds(userId)) {
                    var ov = paperLedger.overview(userId, accountId, null);
                    if (!Boolean.TRUE.equals(ov.get("initialized"))) {
                        continue;
                    }
                    for (var holding : (List<?>) ov.getOrDefault("holdings", List.of())) {
                        if (holding instanceof Map<?, ?> h && symbol.equals(h.get("symbol"))) {
                            sb.append("模拟盘持仓参考: 账户 ").append(ov.get("account_name"))
                                    .append(" 持有 ").append(h.get("qty")).append(" 股")
                                    .append(",成本 ").append(h.get("avg_cost"))
                                    .append(",浮动盈亏 ").append(h.get("pnl")).append("。\n");
                        }
                    }
                }
            }
            return sb.toString().strip();
        } catch (Exception e) {
            return "";   // 持仓面失败不阻断分析（上游同语义）
        }
    }

    private String financialUserPrompt(Map<String, List<Map<String, Object>>> fins,
                                       String symbol, String focus) {
        StringBuilder sb = new StringBuilder();
        sb.append("标的标准代码: ").append(symbol).append('\n');
        sb.append("数据概览: ").append(summarizeFinancials(fins)).append("\n\n");
        sb.append("以下是该标的最新财务数据(JSON 格式,金额单位为元,比率类指标为百分点):\n```json\n")
                .append(toJson(fins)).append("\n```\n");
        String focusInstruction = AiFocusBuilder.build(focus, "财务分析报告");
        if (!focusInstruction.isEmpty()) {
            sb.append('\n').append(focusInstruction);
        }
        return sb.toString();
    }

    /** 上游 _summarize（:60-70）："metrics: 4期 (2024-12-31, ...)" 族。 */
    private static String summarizeFinancials(Map<String, List<Map<String, Object>>> fins) {
        StringBuilder sb = new StringBuilder();
        for (var e : fins.entrySet()) {
            if (e.getValue().isEmpty()) {
                continue;
            }
            List<String> dates = e.getValue().stream()
                    .map(r -> String.valueOf(r.getOrDefault("period_end", ""))).limit(4).toList();
            sb.append(sb.isEmpty() ? "" : "; ").append(e.getKey()).append(": ")
                    .append(e.getValue().size()).append("期 (").append(String.join(", ", dates)).append(")");
        }
        return sb.isEmpty() ? "无数据" : sb.toString();
    }

    /** 指数段（复盘；指数报价面在位才产段）。 */
    private String indicesSection(String asOf) {
        try {
            var quotes = indexQuotes.quotes(List.of("000001.SH", "399001.SZ", "399006.SZ"));
            StringBuilder sb = new StringBuilder("## 主要指数\n");
            int count = 0;
            for (var q : quotes) {
                if (q.get("close") == null) {
                    continue;
                }
                sb.append(q.get("name")).append(' ').append(q.get("close"));
                if (q.get("change_pct") != null) {
                    sb.append(' ').append(q.get("change_pct")).append('%');
                }
                sb.append('\n');
                count++;
            }
            return count > 0 ? sb.toString() : "";
        } catch (Exception e) {
            log.warn("recap indices failed: {}",
                    SafeEcho.sanitize(e.toString()));
            return "";
        }
    }

    private String systemPrompt(String name) {
        try {
            return new String(getClass().getClassLoader()
                    .getResourceAsStream("ai_analyze/" + name + "_system.md").readAllBytes(),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("system prompt resource missing: " + name, e);
        }
    }

    static void emit(Consumer<String> out, Map<String, Object> event) {
        // M61：NDJSON 每事件一个换行——控制器侧 line() 带 \n 而 exe 侧不带，
        // 心跳 ping 与事件连行（移动端逐行解析器实测抓出：meta 被吞）。vendor
        // 旧消费端靠「解析失败跳过」容忍，meta 事件实际一直丢失。
        out.accept(toJson(event) + "\n");
    }

    private static String toJson(Object value) {
        try {
            return new ObjectMapper().writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("json serialize failed", e);
        }
    }

}
