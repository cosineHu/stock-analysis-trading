package com.cosine.stock.app.ai.assistant;

import io.agentscope.core.model.ToolSchema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 助手工具目录（TSP {@code app/custom/assistant/tools.py} 的工具面子集）。
 *
 * <p><b>工具面取舍</b>：上游 22 个工具里，本仓对 6 个没有 app 层数据面（财务四表、
 * 板块轮动、regime、ext 表、同步任务列表、因子排名 Top N）——补它们要先新建 infra
 * 客户端方法与 Exe，不在本次范围。本目录只登记**已有 app 层 Exe 可薄封装**的 12 个，
 * 并在 {@link #SUGGESTS} 里只引导已实现的方向（引导用户问出「本部署不支持」比不提供
 * 这个工具更糟）。偏差登记见 {@code docs/m10b-assistant-deviations.md}。
 *
 * <p>写操作三个（{@code add_to_watchlist} / {@code create_signal_strategy} /
 * {@code sync_data}）在执行前过 {@link PendingActions} 确认闸门。
 */
public final class AssistantToolCatalog {

    /** 需用户点按确认才执行的工具（写操作 / 重计算）。 */
    public static final Map<String, String[]> ACTION_META = Map.of(
            "add_to_watchlist", new String[]{"加入自选", "将修改你的自选列表"},
            "create_signal_strategy", new String[]{"创建自定义信号", "将在信号库写入一个新的信号定义"},
            "sync_data", new String[]{"数据补全/同步", "将从外部数据源拉取数据并写入本地（后台执行）"});

    private static final Map<String, ToolSchema> SCHEMAS = build();

    private AssistantToolCatalog() {
    }

    public static boolean isActionTool(String name) {
        return ACTION_META.containsKey(name);
    }

    public static List<ToolSchema> schemas() {
        return List.copyOf(SCHEMAS.values());
    }

    /** 未知工具名返回 null（调用方据此回填「工具不存在」错误，不静默当 0）。 */
    public static ToolSchema schema(String name) {
        return SCHEMAS.get(name);
    }

    /**
     * 空会话快捷指令。<b>只列已实现工具能回答的方向</b>——上游的财报/板块轮动/
     * regime 引导语在本仓会导向没有数据面的问题。
     */
    public static final List<Map<String, String>> SUGGESTS = List.of(
            suggest("market-overview", "行情与大盘", "今天市场怎么样？",
                    "帮我看看今天的市场总览：涨跌家数、成交额、涨停家数，以及领涨领跌板块。"),
            suggest("index-check", "行情与大盘", "大盘指数现在什么位置",
                    "现在主要指数（上证/深证/创业板/科创50）的涨跌和成交额情况如何？"),
            // M11-P4：情绪周期引导（get_market_regime 已落地，从「引导雷区」转正）
            suggest("regime-phase", "行情与大盘", "市场处于情绪周期什么阶段",
                    "现在市场处于情绪周期的哪个阶段（冰点/启动/主升/高潮/退潮/修复）？"
                            + "连板梯队的高度、宽度和晋级率如何，该以什么姿态应对？"),
            // M58：板块轮动引导（get_sector_rotation 已落地转正，原「引导雷区」清单项）
            suggest("sector-rotation", "行情与大盘", "哪些板块在轮动",
                    "帮我看看最近的板块轮动：哪些题材/行业板块在走强，资金在往哪里切？"),
            // M80：板块资金流引导（get_sector_flow 已落地，盘中资金面方向问题）
            suggest("sector-flow", "行情与大盘", "资金在流进哪些板块",
                    "现在主力资金在流进哪些行业板块、流出哪些？各给几个代表板块和金额。"),
            // M84：股指期货基差引导（get_futures_basis 已落地）
            suggest("futures-basis", "行情与大盘", "期货贴水多少",
                    "IF 股指期货现在相对沪深300 贴水多少？基差在近期处于什么水平，期货活跃度如何？"),
            suggest("stock-quote", "个股", "帮我看看这只股票",
                    "帮我查一下 600519.SH 的最新行情和近 20 个交易日的走势。"),
            suggest("stock-kline", "个股", "这只票最近走势",
                    "600519.SH 最近 60 个交易日的日 K 走势怎么样？主要趋势和波动特征是什么？"),
            suggest("abnormal-check", "行情与大盘", "今天有什么异动",
                    "今天市场上有哪些异动？按重要程度总结一下。"),
            suggest("watchlist-review", "我的", "帮我看看自选",
                    "我自选里的股票今天表现如何？哪些涨得好、哪些在跌？"),
            suggest("lots-review", "我的", "我的持仓怎么样",
                    "我的持仓（批次）今天表现如何？"),
            suggest("screener-run", "策略与信号", "帮我跑个选股",
                    "用 低估值 策略跑一遍选股，看看今天选出哪些股票。"),
            // M12-P1：策略问股（DSA 分析框架语义——先看周期位置再路由框架）
            suggest("strategy-ask", "策略与信号", "现在适合什么分析框架",
                    "结合当前市场情绪周期阶段，帮我看看现在适合参考哪些分析策略框架，"
                            + "并给出框架的核心思路（只讲分析思路，不推荐具体标的）。"),
            suggest("data-coverage", "数据与扩展", "数据齐不齐",
                    "帮我检查一下本地数据覆盖情况，有没有缺数据或落后太多。")
    );

    private static Map<String, String> suggest(String id, String group, String label, String prompt) {
        Map<String, String> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("group", group);
        item.put("label", label);
        item.put("prompt", prompt);
        return Map.copyOf(item);
    }

    // ── schema 定义 ──────────────────────────────────────────────────

    private static Map<String, ToolSchema> build() {
        Map<String, ToolSchema> map = new LinkedHashMap<>();

        map.put("get_stock_quote", schema("get_stock_quote",
                "查个股最新行情快照（价格、涨跌幅、成交额、换手率）。单只或批量。"
                        + "symbols 用 600519.SH 形态。不在实时轮询池内的标的会即时向上游取一次。",
                props("symbols", array(string("600519.SH")), "标的代码列表，1-20 只"),
                List.of("symbols")));

        map.put("get_stock_daily", schema("get_stock_daily",
                "查个股日 K 线（含均线/MACD/KDJ/RSI 等基础指标）。用于趋势、形态、支撑压力判断。",
                merge(props("symbol", string("600519.SH"), "标的代码"),
                        props("days", integer(60), "回看交易日数，5-250，缺省 60")),
                List.of("symbol")));

        map.put("get_market_overview", schema("get_market_overview",
                "查市场总览：涨跌家数、成交额、涨停跌停分布、情绪雷达、板块排名。"
                        + "回答「今天市场怎么样」时优先用它。",
                props("as_of", string("2026-11-11"), "交易日 YYYY-MM-DD，缺省最新分区日"),
                List.of()));

        map.put("get_indices", schema("get_indices",
                "查主要指数行情（上证/深证/创业板/科创50）。不传 symbols 返回核心指数。",
                props("symbols", array(string("000001.SH")), "指数代码列表，缺省核心指数"),
                List.of()));

        // M80：盘中新数据面接线（M72 板块资金流 + M71/M76 指数分时会话）
        map.put("get_sector_flow", schema("get_sector_flow",
                "查板块主力资金流榜（东财口径，行业/概念板块）。"
                        + "回答「资金在流进哪些板块」「谁在流出」时优先用它；"
                        + "数据源抖动时如实返回不可用，不臆造数字。",
                merge(props("tag", string("industry"), "industry=行业 / concept=概念，缺省 industry"),
                        props("side", string("inflow"), "inflow=净流入靠前 / outflow=净流出靠前，缺省 inflow"),
                        props("limit", integer(5), "条数 1-20，缺省 5")),
                List.of()));

        map.put("get_index_minute", schema("get_index_minute",
                "查指数当日盘中分时统计（最新价/相对昨收涨跌幅/开盘/最高/最低/累计成交额，"
                        + "截至末根分钟 bar；非交易时段返回上一会话日并如实标注，"
                        + "备用数据源仅收盘价序列时开高低/成交额如实缺失）。",
                props("symbol", string("000001.SH"), "指数代码，缺省上证指数"),
                List.of()));

        // M84：IF 股指期货基差面（M82/M83 数据面进助手）
        map.put("get_futures_basis", schema("get_futures_basis",
                "查 IF 股指期货主力合约的期现基差与活跃度：IF 最新价、沪深300 现价、"
                        + "基差点数与百分比（贴水/升水）、当日量额、近 5 日合计、"
                        + "基差在近 4/10 期同窗的历史分位（0=最贴水）。"
                        + "回答「期货贴水多少」「基差处于什么位置」「期货活跃度」时优先用它；"
                        + "数据源抖动时如实返回不可用，不臆造数字。",
                props(), List.of()));

        map.put("get_watchlist", schema("get_watchlist",
                "查当前用户自选列表及其实时行情。",
                props(), List.of()));

        map.put("get_abnormal", schema("get_abnormal",
                "查异动监控：盘中异动事件，或收盘后按异动接近度排序的标的。",
                merge(props("scope", string("intraday"), "intraday=盘中异动 / daily=收盘接近度排序"),
                        props("limit", integer(20), "条数上限，1-100，缺省 20")),
                List.of()));

        map.put("get_lots", schema("get_lots",
                "查当前用户的持仓批次（lots）列表。",
                props(), List.of()));

        map.put("run_strategy", schema("run_strategy",
                "用内置选股策略跑一次选股，返回命中标的。可用策略 id 如 low_valuation / "
                        + "ma_golden_cross / limit_up_momentum 等。",
                merge(props("strategy_id", string("low_valuation"), "内置策略 id"),
                        props("pool", array(string("600519.SH")), "可选：限定候选池，缺省全市场"),
                        props("as_of", string("2026-11-11"), "交易日 YYYY-MM-DD，缺省最新")),
                List.of("strategy_id")));

        map.put("get_factor_values", schema("get_factor_values",
                "查指定标的最近交易日的因子取值（内置因子 + 注册的用户因子）。",
                merge(props("symbols", array(string("600519.SH")), "标的代码列表，1-20 只"),
                        props("factors", array(string("momentum_20d")), "因子 id 列表，1-20 个")),
                List.of("symbols", "factors")));

        map.put("check_data_coverage", schema("check_data_coverage",
                "检查本地数据覆盖情况：enriched 分区范围、行数、标的数，以及是否落后于最近交易日。",
                props(), List.of()));

        // ── M58 二次扩容（M10b deviations 一「未实现」清单按现状重对账）：
        // 下列 4 个上游工具的数据面自 M10b 后已在 app 层落地，迁入工具面。
        map.put("get_stock_analysis", schema("get_stock_analysis",
                "个股分析：基于 120 日日线计算关键价位（支撑/压力/枢轴/布林等）与文字摘要，附最新收盘。"
                        + "回答「这只票怎么看」「关键价位在哪」时优先用它。",
                props("symbol", string("600519.SH"), "标的代码"),
                List.of("symbol")));

        map.put("get_sector_rotation", schema("get_sector_rotation",
                "板块轮动：concept/industry 板块榜（涨幅/活跃度）与切换事件。"
                        + "回答「哪些板块在轮动」「资金去哪了」时用它。",
                merge(props("kind", string("concept"), "concept=题材 / industry=行业，缺省 concept"),
                        props("top", integer(20), "板块数上限，10-50，缺省 20")),
                List.of()));

        map.put("list_signals", schema("list_signals",
                "查当前用户的自定义信号库（csg_ 列定义清单）。回答「我建过哪些信号」"
                        + "或确认 create_signal_strategy 写入结果时用它。",
                props(), List.of()));

        map.put("get_sync_status", schema("get_sync_status",
                "查数据任务进度：最近 5 次盘后管道作业状态。sync_data 触发后用它轮询"
                        + "（隔几秒再查，不要高频轮询；任务单飞，重复触发只会复用）。",
                props(), List.of()));

        // ── M59 三工具（上游缺口 8 → 剩 2）：财务本地表 + 扩展数据表。
        map.put("get_financials", schema("get_financials",
                "查个股财务报表数据（本地已同步的最近几个报告期，不回源）。"
                        + "table: metrics(核心指标)/income(利润)/balance_sheet(资产负债)/"
                        + "cash_flow(现金流)/shares(股本)。本地暂无数据时如实返回空，"
                        + "可提示用户在数据页同步财务表。",
                merge(props("symbol", string("600519.SH"), "标的代码"),
                        props("table", string("metrics"), "报表类型，缺省 metrics"),
                        props("periods", integer(4), "最近 N 个报告期，1-8，缺省 4")),
                List.of("symbol")));

        map.put("list_ext_tables", schema("list_ext_tables",
                "列出用户配置的扩展数据表（模式/字段/说明/最新数据日）。"
                        + "回答「我上传/拉取过哪些扩展数据」或为 query_ext_table 选表时用。",
                props(), List.of()));

        map.put("query_ext_table", schema("query_ext_table",
                "读一张扩展数据表的行。filter=字段:值1|值2 等值过滤，sort=字段:desc 排序，"
                        + "date 指定快照日（时序表可省略取最新），limit 封顶 100。"
                        + "先用 list_ext_tables 拿表 id 与字段名。",
                merge(props("table", string("north_flow"), "扩展表 id"),
                        props("date", string("2026-11-19"), "快照日 YYYY-MM-DD，缺省最新"),
                        props("filter", string("board:主板"), "字段:值1|值2 等值过滤"),
                        props("sort", string("amount:desc"), "字段[:asc|desc] 排序"),
                        props("limit", integer(20), "行数上限，1-100，缺省 20")),
                List.of("table")));

        // M11-P4：市场环境（情绪周期）工具——regime 数据面已 Java 主干轨落地
        // （RegimeBuilderExe + /api/regime/*），从「未接入」清单迁入工具面。
        map.put("get_market_regime", schema("get_market_regime",
                "查市场环境与情绪周期：当前所处阶段（冰点/启动/主升/高潮/退潮/修复）、5 档环境状态、"
                        + "连板梯队驱动指标（高度/宽度/晋级率/封板率）与阶段应对提示。"
                        + "回答「市场处于什么阶段」「该防守还是进攻」「情绪周期位置」时优先用它。",
                props("days", integer(60), "5 档状态分布回看交易日数，7-1000，缺省 60"),
                List.of()));

        // M13-P3：环境历史时序（时光机）——时间维问题的数据面。与 get_market_regime
        // （当前态）互补：「最近 N 天有几天冰点」「上月初和现在差在哪」用它。
        map.put("get_regime_history", schema("get_regime_history",
                "查市场环境历史时序：最近 N 个交易日逐日紧凑行（日期/阶段/状态/综合分/涨停跌停/涨跌家数/成交额）。"
                        + "回答「最近 30 天有几天冰点」「月初和现在环境差在哪」「上一轮主升是什么时候结束」等"
                        + "跨日时间维问题时用它；只看当前阶段用 get_market_regime。",
                props("days", integer(30), "回看交易日数，1-250，缺省 30"),
                List.of()));

        // M12-P1：分析策略框架（DSA strategies/*.yaml 15 套，StrategyLibrary）。
        // 与 run_strategy（选股，产出标的清单）不同：这里是「怎么看」的分析
        // 框架（instructions 方法论全文），不荐股。
        map.put("list_strategies", schema("list_strategies",
                "列出内置分析策略框架（多头趋势/缩量回踩/缠论/龙头/情绪周期等），每套含适用行情标签。"
                        + "与 get_market_regime 配合使用：先看当前阶段，再按 regime 标签过滤挑框架。",
                props("regime", string("trending_up"),
                        "可选：按行情标签过滤（trending_up/trending_down/sideways/volatile/sector_hot）"),
                List.of()));

        map.put("get_strategy_detail", schema("get_strategy_detail",
                "取单个分析策略框架的完整方法论（分析框架 instructions 全文 + 七条交易理念编号）。"
                        + "name 支持英文名或中文别名（如 bull_trend / 趋势 / 龙头）。",
                props("name", string("bull_trend"), "策略英文名或中文别名"),
                List.of("name")));

        // M12-P2.6：查研究档案（VT 闭环——存档可被对话取回）
        map.put("search_research_artifacts", schema("search_research_artifacts",
                "查当前用户的研究档案（历史判断快照）：按主题关键词或正文关键词检索，"
                        + "返回快照的结论/证据/环境快照。用户问「我之前对 XX 怎么判断」「上次说过什么」时用它。",
                merge(props("subject", string("600519.SH"), "主题关键词（标的代码或主题词，可选）"),
                        props("keyword", string("止损"), "正文/标题关键词（可选）"),
                        props("limit", integer(8), "条数上限，1-20，缺省 8")),
                List.of()));

        // M15-P4：回测运行历史（V40 留痕表读面）——「验证可存续」之后是「验证可对答」。
        // 用户问「上次均线多头回测结果」「最近几次失败的回测」时用它；只读、
        // 仅本人留痕（跨用户查无此条）。发起新回测不在本工具（桌面/移动回测页）。
        map.put("get_backtest_runs", schema("get_backtest_runs",
                "查当前用户的策略回测运行历史（持久留痕，不随重启丢失）：每行含策略/区间/"
                        + "状态/总收益/最大回撤/夏普/笔数。回答「上次 XX 回测结果如何」「最近跑过哪些回测」"
                        + "「失败的回测」等问题时用它。",
                merge(props("limit", integer(5), "条数上限，1-20，缺省 5（倒序最新在前）"),
                        props("status", string("SUCCEEDED"),
                                "可选过滤：SUCCEEDED / FAILED / CANCELLED，缺省不过滤")),
                List.of()));

        // M16-P4：选股命中回灌统计（V41）——「验证可深化」的对答面。
        // 用户问「XX 策略历史命中率怎么样」「选股信号准不准」时用它；只读、
        // 仅本人数据。红线：统计只呈现事实，不含任何策略优劣评价或荐股语义。
        map.put("get_signal_stats", schema("get_signal_stats",
                "查当前用户选股策略的历史命中统计（信号到期回灌：1/3/5/10 交易日前向"
                        + "收益 > 0 记命中）。每行含策略/视野/样本数 n/命中率/平均超额。"
                        + "回答「XX 策略历史命中率怎么样」「我的选股信号准不准」时用它；"
                        + "样本数少时如实说明样本不足，不做策略优劣判断。",
                props("strategy_id", string("ma_cross"),
                        "可选：限定单个策略 id（缺省汇总全部策略）"),
                List.of()));

        // ── 写操作（过确认闸门）──────────────────────────────────────

        map.put("add_to_watchlist", schema("add_to_watchlist",
                "把标的加入当前用户自选。需要用户点确认才执行。",
                merge(props("symbols", array(string("600519.SH")), "标的代码列表，1-20 只"),
                        props("note", string(""), "备注，可选")),
                List.of("symbols")));

        map.put("create_signal_strategy", schema("create_signal_strategy",
                "创建一个自定义信号定义（字段+运算符+阈值组合）。需要用户点确认才执行。"
                        + "条件形如 [{\"left\":\"close\",\"op\":\">\",\"right\":\"field:ma20\"}]。",
                merge(props("id", string("my_signal"), "信号 id，小写字母数字下划线，1-40 字符"),
                        props("name", string("我的信号"), "展示名称"),
                        props("kind", string("exit"), "entry / exit / both"),
                        props("conditions", array(object()), "条件数组，至少一条")),
                List.of("id", "name", "kind", "conditions")));

        map.put("sync_data", schema("sync_data",
                "触发本地数据补全（盘后管道）。后台执行，立即返回。需要用户点确认。",
                props(), List.of()));

        return map;
    }

    // ── JSON Schema 小工具 ──────────────────────────────────────────

    private static ToolSchema schema(String name, String description,
                                     Map<String, Object> properties, List<String> required) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", properties);
        parameters.put("required", required);
        return ToolSchema.builder()
                .name(name)
                .description(description)
                .parameters(parameters)
                .build();
    }

    private static Map<String, Object> props() {
        return new LinkedHashMap<>();
    }

    private static Map<String, Object> props(String key, Map<String, Object> spec, String description) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, describe(spec, description));
        return map;
    }

    /** 合并多个属性块（每个 props(...) 产出一块）。 */
    @SafeVarargs
    private static Map<String, Object> merge(Map<String, Object> base, Map<String, Object>... more) {
        for (Map<String, Object> block : more) {
            base.putAll(block);
        }
        return base;
    }

    private static Map<String, Object> describe(Map<String, Object> spec, String description) {
        spec.put("description", description);
        return spec;
    }

    private static Map<String, Object> string(String example) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("type", "string");
        if (example != null && !example.isEmpty()) {
            spec.put("example", example);
        }
        return spec;
    }

    private static Map<String, Object> integer(int example) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("type", "integer");
        spec.put("example", example);
        return spec;
    }

    private static Map<String, Object> object() {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("type", "object");
        return spec;
    }

    private static Map<String, Object> array(Map<String, Object> item) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("type", "array");
        spec.put("items", item);
        return spec;
    }
}
