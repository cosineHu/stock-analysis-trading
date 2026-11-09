package com.cosine.stock.app.ai.research;

import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.backtest.BacktestJobRegistry;
import com.cosine.stock.app.backtest.BacktestRequests;
import com.cosine.stock.app.factor.FactorBacktestExe;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.screener.ScreenerRunRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 研究 Agent 自研工具 ×4（票 M6-02，spec Q8 护栏）：ReAct Agent 的聚合域薄包装，
 * 全部只读或同步回测薄入口，不落写业务状态。
 *
 * <p><b>每会话新实例</b>：构造时固化会话属主（ownerUsername），工具体在桥接的
 * SecurityContext 下执行——BacktestJobExe/FactorBacktestExe/配额闸均经
 * {@code UserContextResolver} 读 thread-local 取当前用户，而 agent 工具调用
 * 发生在 Reactor 线程上无请求上下文；桥接后回测配额/作业归属正确落在会话
 * 属主（spec Q3 密钥/资源归属同口径）。Toolkit 由 ResearchAgentFactory 每会话
 * 构建（Toolkit 模板语义，agentscope "Toolkit safe to share via build() 深拷贝"）。
 *
 * <p><b>护栏（Q8）</b>：单工具超时（{@code app.ai.research.tool-timeout-seconds}，
 * 缺省 {@value #DEFAULT_TOOL_TIMEOUT_SECONDS}s）；结果 &gt;{@value #MAX_RESULT_BYTES}
 * 字节摘要化截断（防上下文爆炸）；工具异常/超时 → 错误文本回 Agent 不中断会话
 * （spec Q8「MCP 失败降级为错误文本」同款语义覆盖自研工具）。
 *
 * <p>guardExecutor 用虚拟线程 per-task 执行器：仅作超时 join 的载体（域调用自身
 * 阻塞），实例被会话遗弃后无驻留线程，无需显式关闭。
 */
public class ResearchTools {

    private static final Logger log = LoggerFactory.getLogger(ResearchTools.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单工具缺省超时（秒）——与 {@code app.ai.research.tool-timeout-seconds} 缺省一致。 */
    public static final int DEFAULT_TOOL_TIMEOUT_SECONDS = 120;

    /** 工具结果上限（UTF-8 字节），超出截断并标注（spec Q8）。 */
    public static final int MAX_RESULT_BYTES = 32 * 1024;

    private final String ownerUsername;
    private final ParquetEnrichedRepository enriched;
    private final ScreenerRunRepository screenerRuns;
    private final UserRepository users;
    private final BacktestJobExe backtestJobs;
    private final FactorBacktestExe factorBacktest;
    private final com.cosine.stock.app.strategy.StrategyLibrary strategies;
    private final Duration toolTimeout;
    private final ExecutorService guardExecutor;

    public ResearchTools(String ownerUsername, ParquetEnrichedRepository enriched,
                         ScreenerRunRepository screenerRuns, UserRepository users,
                         BacktestJobExe backtestJobs, FactorBacktestExe factorBacktest,
                         com.cosine.stock.app.strategy.StrategyLibrary strategies,
                         Duration toolTimeout) {
        this.ownerUsername = ownerUsername;
        this.enriched = enriched;
        this.screenerRuns = screenerRuns;
        this.users = users;
        this.backtestJobs = backtestJobs;
        this.factorBacktest = factorBacktest;
        this.strategies = strategies;
        this.toolTimeout = toolTimeout == null ? Duration.ofSeconds(DEFAULT_TOOL_TIMEOUT_SECONDS) : toolTimeout;
        this.guardExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("research-tool-", 0).factory());
    }

    // ── 工具（吸收矩阵 2026-09-13 起 ×4→×7：策略库两件，DSA strategies 资产，改进项10 相关性分析） ──

    /** 策略库一览（紧凑行）：名称/别名/类别/适配行情/一句话——Agent 先选后取全文。 */
    @Tool(name = "list_strategies",
            description = "列出内置自然语言分析策略库（DSA 移植 15 套）：策略名/中文别名/类别/"
                    + "适配行情标签(trending_up|sideways|volatile|sector_hot|trending_down)/一句话说明。"
                    + "分析个股前可先按行情路由选策略，再用 get_strategy_detail 取完整框架。")
    public String listStrategies() {
        return guarded("list_strategies", () -> {
            var rows = new java.util.ArrayList<java.util.Map<String, Object>>();
            for (var a : strategies.all()) {
                rows.add(java.util.Map.of(
                        "name", a.name(),
                        "display_name", a.displayName(),
                        "aliases", String.join("/", a.aliases()),
                        "category", a.category(),
                        "market_regimes", String.join(",", a.marketRegimes())));
            }
            return java.util.Map.of("count", rows.size(), "strategies", rows);
        });
    }

    /**
     * 策略详情（吸收改进项 09 渐进披露）：缺省回<b>骨架</b>（元信息 + instructions
     * 标题行结构 + 字节数），section=instructions 按节取全文——Agent 先 list 后
     * 骨架定位、确需再取全文，控制上下文预算（VT skills 渐进披露语义）。
     */
    @Tool(name = "get_strategy_detail",
            description = "取单个策略的详情。缺省返回骨架（元信息+分析框架标题结构+全文长度）；"
                    + "section=instructions 返回完整中文分析框架（分析步骤/交易建议输出要求/评分调整建议）。"
                    + "按策略名或中文别名精确匹配。建议先看骨架再按需取全文以节省上下文。")
    public String getStrategyDetail(
            @ToolParam(name = "key", description = "策略名或中文别名，如 bull_trend / 龙头 / 缩量回踩",
                    required = true)
            String key,
            @ToolParam(name = "section", description = "可选：instructions=分析框架全文；缺省=骨架",
                    required = false)
            String section) {
        return guarded("get_strategy_detail", () -> {
            String requested = section == null || section.isBlank() ? null : section.trim();
            return strategies.byNameOrAlias(key)
                .<Object>map(a -> {
                    if ("instructions".equals(requested)) {
                        return java.util.Map.<String, Object>of(
                                "name", a.name(),
                                "display_name", a.displayName(),
                                "instructions", a.instructions());
                    }
                    // 骨架：标题行（**xx** / N. / x. 开头）+ 每标题下首行，附全文长度
                    java.util.List<String> outline = new java.util.ArrayList<>();
                    String prevHeading = null;
                    for (String line : a.instructions().split("\n")) {
                        String t = line.strip();
                        if (t.isEmpty()) {
                            continue;
                        }
                        boolean heading = (t.startsWith("**") && t.endsWith("**"))
                                || t.matches("\\d+\\.\\s.*");
                        if (heading) {
                            outline.add(t);
                            prevHeading = t;
                        } else if (prevHeading != null && outline.size() < 40) {
                            outline.add("    " + (t.length() > 60 ? t.substring(0, 60) + "…" : t));
                            prevHeading = null;   // 每标题只带首行
                        }
                    }
                    return java.util.Map.<String, Object>of(
                            "name", a.name(),
                            "display_name", a.displayName(),
                            "description", a.description(),
                            "category", a.category(),
                            "core_rules", a.coreRules(),
                            "market_regimes", a.marketRegimes(),
                            "instructions_outline", outline,
                            "instructions_bytes", a.instructions().length(),
                            "hint", "section=instructions 取全文");
                })
                .orElseGet(() -> java.util.Map.of(
                        "error", "策略不存在: " + key,
                        "hint", "先调 list_strategies 查看可用策略"));
            });
    }

    /**
     * 协整/配对分析（吸收改进项 10，EG 两步法）：两标的价格对齐 → Pearson
     * 对数收益相关（短期联动）+ OLS 对冲比率 β + 残差 DF 检验（协整显著性三档）
     * + 价差 z-score（配对入场参考）。纯数学在 domain/quant/Cointegration。
     */
    @Tool(name = "correlation_analysis",
            description = "两标的协整/配对分析（EG 两步法）：对数收益相关（短期联动）、OLS 对冲比率 beta、"
                    + "残差平稳性检验（协整 1%/5%/10% 显著性）、价差 z-score。用于配对交易与相关性研究。"
                    + "样本为两标的共同交易日的盘后收盘（enriched），不足 "
                    + com.cosine.stock.domain.quant.Cointegration.MIN_SAMPLE + " 个交易日不可判定。")
    public String correlationAnalysis(
            @ToolParam(name = "symbol_a", description = "标的 A 代码（如 600519.SH）", required = true)
            String symbolA,
            @ToolParam(name = "symbol_b", description = "标的 B 代码", required = true)
            String symbolB,
            @ToolParam(name = "days", description = "回看交易日数，30-250，缺省 120", required = false)
            Integer days) {
        return guarded("correlation_analysis", () -> {
            int n = clamp(days == null ? 120 : days, 30, 250);
            String codeA = normalizeSymbol(symbolA);
            String codeB = normalizeSymbol(symbolB);
            // 共同交易日对齐（任一标的无行情的日期剔除）
            Map<java.time.LocalDate, Double> seriesA = closeSeries(codeA, n);
            Map<java.time.LocalDate, Double> seriesB = closeSeries(codeB, n);
            List<java.time.LocalDate> common = new ArrayList<>(seriesA.keySet());
            common.retainAll(seriesB.keySet());
            List<java.time.LocalDate> dates = common.stream().sorted().toList();
            if (dates.size() < com.cosine.stock.domain.quant.Cointegration.MIN_SAMPLE) {
                return Map.of("symbol_a", codeA, "symbol_b", codeB,
                        "common_days", dates.size(),
                        "note", "共同交易日不足 " + com.cosine.stock.domain.quant.Cointegration.MIN_SAMPLE
                                + "，不可判定（不臆造）");
            }
            double[] logA = new double[dates.size()];
            double[] logB = new double[dates.size()];
            for (int i = 0; i < dates.size(); i++) {
                logA[i] = Math.log(seriesA.get(dates.get(i)));
                logB[i] = Math.log(seriesB.get(dates.get(i)));
            }
            var r = com.cosine.stock.domain.quant.Cointegration.engleGranger(logA, logB);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("symbol_a", codeA);
            out.put("symbol_b", codeB);
            out.put("common_days", r.n());
            out.put("log_return_correlation", round4(r.correlation()));
            out.put("hedge_beta", round4(r.beta()));
            out.put("adf_stat", round4(r.adfStat()));
            out.put("cointegrated_10pct", r.coint10Pct());
            out.put("cointegrated_5pct", r.coint5Pct());
            out.put("cointegrated_1pct", r.coint1Pct());
            out.put("spread_z_score", Double.isNaN(r.spreadZScore())
                    ? null : round4(r.spreadZScore()));
            out.put("note", "协整=残差平稳（ADF<EG 临界值）；小样本效力有限，z-score 为全窗口口径");
            return out;
        });
    }

    /** 收盘价序列（date→close，最近 n 交易日；enriched 缺行日期天然缺席）。 */
    private Map<java.time.LocalDate, Double> closeSeries(String thscode, int n) {
        Map<java.time.LocalDate, Double> out = new LinkedHashMap<>();
        for (EnrichedRow row : enriched.readDaily(thscode, n)) {
            if (row.close() > 0) {
                out.put(row.date(), row.close());
            }
        }
        return out;
    }

    @Tool(name = "get_indicators",
            description = "获取单只 A 股标的近 N 个交易日的盘后 enriched 指标行（开高低收/成交量额/换手率/连板高度）。"
                    + "数据来自盘后管道产物（enriched parquet）；无数据时返回空 rows 并附原因。")
    public String getIndicators(
            @ToolParam(name = "symbol", description = "标的代码，支持 TSP 证券代码形态（如 600519.SH）或 6 位数字（自动补交易所后缀）",
                    required = true)
            String symbol,
            @ToolParam(name = "days", description = "回看交易日数，1-250，缺省 20", required = false)
            Integer days) {
        return guarded("get_indicators", () -> {
            int n = clamp(days == null ? 20 : days, 1, 250);
            String thscode = normalizeSymbol(symbol);
            List<EnrichedRow> rows = enriched.readDaily(thscode, n);
            if (rows.isEmpty()) {
                return Map.of("symbol", thscode, "rows", List.of(),
                        "note", "无 enriched 数据（检查代码拼写，或该标的未覆盖/盘后管道未运行）");
            }
            List<Map<String, Object>> compact = new ArrayList<>();
            Double prevClose = null;
            for (EnrichedRow row : rows) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("date", row.date().toString());
                line.put("close", row.close());
                if (prevClose != null && prevClose != 0) {
                    line.put("change_pct", round4((row.close() - prevClose) / prevClose * 100));
                }
                line.put("volume", row.volume());
                line.put("amount", row.amount());
                line.put("turnover_rate", row.turnoverRate());
                if (row.consecutiveLimitUps() > 0) {
                    line.put("limit_up_streak", row.consecutiveLimitUps());
                }
                if (row.consecutiveLimitDowns() > 0) {
                    line.put("limit_down_streak", row.consecutiveLimitDowns());
                }
                compact.add(line);
                prevClose = row.close();
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("symbol", thscode);
            body.put("rows_returned", compact.size());
            body.put("rows", compact);
            return body;
        });
    }

    @Tool(name = "run_screener",
            description = "查询某选股策略当日（今日）的最新运行快照：命中数量与 Top 标的列表。"
                    + "读取 screener 已运行结果，不会新发起选股运行；当日无运行记录时如实说明。")
    public String runScreener(
            @ToolParam(name = "strategy_id", description = "选股策略 id（screener strategyKey，如 low_valuation）",
                    required = true)
            String strategyId,
            @ToolParam(name = "top", description = "返回 Top 标的数，1-50，缺省 10", required = false)
            Integer top) {
        return guarded("run_screener", () -> {
            int n = clamp(top == null ? 10 : top, 1, 50);
            LocalDate today = LocalDate.now();
            // guarded() 已桥接属主上下文，ownerUserId 直读
            List<ScreenerRunRepository.ScreenerRunRow> rows = screenerRuns.forDay(ownerUserId(), today);
            if (rows.isEmpty()) {
                // 会话属主当日无运行 → 回退首个 ACTIVE ADMIN 用户域（LiveInputPackSource
                // specialist 面/M4 借域先例：工作台选股通常由 admin 执行）
                long adminId = firstAdminId();
                if (adminId > 0) {
                    rows = screenerRuns.forDay(adminId, today);
                }
            }
            ScreenerRunRepository.ScreenerRunRow latest = null;
            for (ScreenerRunRepository.ScreenerRunRow row : rows) {
                if (row.strategyKey() != null && row.strategyKey().equals(strategyId)) {
                    latest = row;   // forDay created_at ASC → 后到者胜（最新）
                }
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("strategy_id", strategyId);
            body.put("as_of", today.toString());
            if (latest == null) {
                body.put("found", false);
                body.put("note", "该策略今日无运行记录（可在选股页运行后查询）");
                return body;
            }
            body.put("found", true);
            body.put("row_count", latest.rowCount());
            body.put("top_symbols", topSymbols(latest.snapshotJson(), n));
            return body;
        });
    }

    @Tool(name = "run_backtest",
            description = "对指定策略在给定标的集与日期区间执行同步回测（等全部候选跑完），"
                    + "返回 run_id 与核心指标（total_return/annual_return/max_drawdown/sharpe/win_rate 等）。"
                    + "可耗时 1-2 分钟；建议标的 ≤ 20 只、区间 ≤ 1 年。run_id 可用于前端回测页深链。")
    public String runBacktest(
            @ToolParam(name = "strategy_id", description = "回测策略 id（内置策略，如 ma_golden_cross）",
                    required = true)
            String strategyId,
            @ToolParam(name = "symbols", description = "标的代码列表（600519.SH 形态），1-20 只",
                    required = true)
            List<String> symbols,
            @ToolParam(name = "start", description = "开始日期 yyyy-MM-dd", required = true)
            String start,
            @ToolParam(name = "end", description = "结束日期 yyyy-MM-dd（含），缺省最新 enriched 分区日", required = false)
            String end) {
        return guarded("run_backtest", () -> {
            if (symbols == null || symbols.isEmpty() || symbols.size() > 20) {
                return Map.of("status", "invalid", "error", "symbols 必须为 1-20 只");
            }
            LocalDate startDate = parseDate(start);
            if (startDate == null) {
                return Map.of("status", "invalid", "error", "start 日期格式应为 yyyy-MM-dd");
            }
            LocalDate endDate = end == null ? enriched.latestPartitionDate() : parseDate(end);
            if (endDate == null) {
                return Map.of("status", "invalid",
                        "error", "end 日期格式应为 yyyy-MM-dd（或省略取最新数据日）");
            }
            BacktestRequests.StrategyParams params = new BacktestRequests.StrategyParams(
                    strategyId, List.copyOf(symbols), startDate, endDate,
                    null, null, "close_t", null, null,
                    0.0002, null, null, 5.0,
                    10, 1.0, 1_000_000.0, "equal", "position", 5, "stock", false, null,
                    null, null, false);
            BacktestJobExe.Launch launch = backtestJobs.launchStrategy(params);
            BacktestJobRegistry.Job job = launch.job();
            long deadline = System.nanoTime() + toolTimeout.toNanos();
            while (!job.done() && System.nanoTime() < deadline) {
                try {
                    TimeUnit.MILLISECONDS.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("strategy_id", strategyId);
            body.put("symbols", symbols);
            body.put("start", startDate.toString());
            body.put("end", endDate.toString());
            if (!job.done()) {
                body.put("status", "timeout");
                body.put("error", "回测在 " + toolTimeout.toSeconds() + "s 内未完成，建议缩小区间/标的数后重试");
                return body;
            }
            if (job.error() != null) {
                body.put("status", "failed");
                body.put("error", job.error());
                return body;
            }
            body.put("status", "succeeded");
            body.put("run_id", runIdOf(job.result()));
            body.put("reused_existing", !launch.created());
            body.put("stats", statsOf(job.result()));
            return body;
        });
    }

    @Tool(name = "get_factor_ic",
            description = "对单因子执行 IC 信息系数检验（近 N 个交易日横截面），"
                    + "返回 ic_mean/ic_std/ir/ic_win_rate/coverage/turnover/long_short_sharpe 与 error 归因。"
                    + "用于评估因子选股有效性。")
    public String getFactorIc(
            @ToolParam(name = "factor_name", description = "因子名（enriched 列名，如 turnover_rate / ma_golden_cross）",
                    required = true)
            String factorName,
            @ToolParam(name = "days", description = "回看交易日数，20-750，缺省 250", required = false)
            Integer days) {
        return guarded("get_factor_ic", () -> {
            int n = clamp(days == null ? 250 : days, 20, 750);
            List<LocalDate> partitions = enriched.partitionDatesDesc();
            if (partitions.isEmpty()) {
                return Map.of("factor_name", factorName, "error", "无 enriched 分区（先运行盘后管道）");
            }
            LocalDate end = partitions.get(0);
            LocalDate start = partitions.get(Math.min(n, partitions.size()) - 1);
            // TSP/REST 缺省同款：n_groups=5/rebalance=monthly/weight=equal（FactorBacktestTspController）
            Map<String, Object> payload = factorBacktest.run(factorName, null, start, end, false,
                    5, "monthly", "equal", null, null, "stock", null, null);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("factor_name", factorName);
            body.put("start", start.toString());
            body.put("end", end.toString());
            body.put("ic_mean", payload.get("ic_mean"));
            body.put("ic_std", payload.get("ic_std"));
            body.put("ir", payload.get("ir"));
            body.put("ic_win_rate", payload.get("ic_win_rate"));
            body.put("coverage", payload.get("coverage"));
            body.put("turnover", payload.get("turnover"));
            body.put("long_short_sharpe", payload.get("long_short_sharpe"));
            body.put("n_symbols", payload.get("n_symbols"));
            body.put("n_dates", payload.get("n_dates"));
            body.put("error", payload.get("error"));
            return body;
        });
    }

    // ── 护栏（Q8）：超时/截断/异常降级 + 用户上下文桥接 ──────────────────

    /** 统一护栏执行：超时 → 错误文本；异常 → 错误文本；结果序列化后超限截断。 */
    String guarded(String toolName, Supplier<Object> body) {
        Future<Object> future = guardExecutor.submit(() -> withOwner(body));
        Object result;
        try {
            result = future.get(toolTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            log.warn("research tool {} timeout after {}s", toolName, toolTimeout.toSeconds());
            return errorText(toolName, "工具超时（>" + toolTimeout.toSeconds() + "s），请缩小请求范围或稍后重试");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return errorText(toolName, "工具执行被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.info("research tool {} failed: {}", toolName, cause.toString());
            return errorText(toolName, cause.getMessage() == null
                    ? cause.getClass().getSimpleName() : cause.getMessage());
        }
        try {
            return truncate(JSON.writeValueAsString(result == null ? Map.of() : result), MAX_RESULT_BYTES);
        } catch (Exception e) {
            return errorText(toolName, "结果序列化失败: " + e.getClass().getSimpleName());
        }
    }

    /** 会话属主 SecurityContext 桥接：工具线程内 UserContextResolver/配额闸可取当前用户。 */
    <T> T withOwner(Supplier<T> body) {
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(new UsernamePasswordAuthenticationToken(ownerUsername, "N/A", List.of()));
        SecurityContextHolder.setContext(ctx);
        try {
            return body.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 结果截断（UTF-8 字节口径）：保留头部 + 截断标注（spec Q8 防上下文爆炸）。 */
    static String truncate(String text, int maxBytes) {
        if (text == null) {
            return null;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int cut = maxBytes;
        while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
            cut--;   // 不切断多字节字符
        }
        String head = new String(bytes, 0, cut, StandardCharsets.UTF_8);
        return head + "...[截断,原始 " + bytes.length + " 字节超 " + maxBytes + " 上限]";
    }

    // ── 内部小件 ─────────────────────────────────────────────────────────

    private long ownerUserId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new IllegalStateException("no authenticated user in context");
        }
        return users.findByUsername(authentication.getName())
                .map(UserEntity::getId)
                .orElseThrow(() -> new IllegalStateException(
                        "authenticated user missing in store: " + authentication.getName()));
    }

    private long firstAdminId() {
        return users.findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE").stream()
                .filter(u -> u.getId() != null)
                .findFirst()
                .map(UserEntity::getId)
                .orElse(-1L);
    }

    /** TSP thscode 形态归一：6 位数字 → 6 开头补 .SH，其余补 .SZ；已带后缀原样。 */
    static String normalizeSymbol(String symbol) {
        if (symbol == null) {
            return null;
        }
        String s = symbol.trim();
        if (s.matches("\\d{6}")) {
            return (s.startsWith("6") ? s + ".SH" : s + ".SZ");
        }
        return s;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static LocalDate parseDate(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(text.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static double round4(double v) {
        return Math.round(v * 10000d) / 10000d;
    }

    /** 运行快照 JSON 里的 Top 标的（shape.rows[].symbol；脏写/异形 → 空表）。 */
    static List<String> topSymbols(String snapshotJson, int limit) {
        List<String> symbols = new ArrayList<>();
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return symbols;
        }
        try {
            JsonNode rows = JSON.readTree(snapshotJson).get("rows");
            if (rows == null || !rows.isArray()) {
                return symbols;
            }
            for (JsonNode row : rows) {
                JsonNode symbol = row.get("symbol");
                if (symbol != null && !symbol.isNull() && !symbol.asText().isBlank()) {
                    symbols.add(symbol.asText());
                }
                if (symbols.size() >= limit) {
                    break;
                }
            }
        } catch (Exception ignored) {
            // 脏快照防御性解析：返回已解析部分
        }
        return symbols;
    }

    private static Object runIdOf(Object result) {
        if (result instanceof Map<?, ?> map && map.get("run_id") != null) {
            return map.get("run_id");
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> statsOf(Object result) {
        if (result instanceof Map<?, ?> map && map.get("stats") instanceof Map<?, ?> stats) {
            return (Map<String, Object>) stats;
        }
        return Map.of();
    }

    private static String errorText(String toolName, String message) {
        return "{\"tool\":\"" + toolName + "\",\"error\":\"" + escape(message) + "\"}";
    }

    private static String escape(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "").replace("\t", " ");
    }
}
