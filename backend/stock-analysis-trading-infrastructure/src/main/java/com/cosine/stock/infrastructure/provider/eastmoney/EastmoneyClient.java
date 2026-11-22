package com.cosine.stock.infrastructure.provider.eastmoney;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 东方财富 datacenter 公开数据端点客户端（票 M8-01b）：个股级 A 股预约披露。
 *
 * <p><b>端点与契约（实测留证 2026-09-10，本类 Javadoc 即契约快照——port-trace
 * Tier C 登记，上游无 docs/api 契约文件）</b>：
 * {@code GET https://datacenter-web.eastmoney.com/api/data/v1/get}
 * {@code ?reportName=RPT_PUBLIC_BS_APPOIN&columns=ALL&pageSize=200&pageNumber=N}
 * {@code &sortColumns=APPOINT_PUBLISH_DATE&sortTypes=1&filter=(REPORT_DATE='yyyy-MM-dd')}
 * ——AKShare 预约披露接口底层同源；免注册免 token；**必须带浏览器 User-Agent**
 * （实测缺失被拒）。响应：{@code {version, result:{pages, data:[…]}, success, code, message}}
 * ——success=false/code=9201=「返回数据为空」（该报告期尚未开放预约，正常行为非故障）。
 *
 * <p>关键字段：SECURITY_CODE/SECURITY_NAME_ABBR/SECUCODE/REPORT_TYPE_NAME/
 * APPOINT_PUBLISH_DATE/FIRST_APPOINT_DATE/SECOND_CHANGE_DATE/THIRD_CHANGE_DATE/
 * ACTUAL_PUBLISH_DATE/IS_PUBLISH（'1'=已披露）/TRADE_MARKET/BOARD_NAME。
 * 分页逐页取至 pages 上限或 maxRows 截断。
 *
 * <p>失败语义：HTTP 非 200/超时/JSON 解析失败 → 返回 null（调用方降级为
 * degraded 面如实标注——M7 模式）；「数据为空」不是失败 → 空清单。
 */
@Component
public class EastmoneyClient {

    private static final Logger log = LoggerFactory.getLogger(EastmoneyClient.class);

    public static final String DEFAULT_BASE_URL = "https://datacenter-web.eastmoney.com";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) QuantWorkbench/0.1";

    private final String baseUrl;
    private final HttpClient http;

    public EastmoneyClient() {
        this(DEFAULT_BASE_URL);
    }

    public EastmoneyClient(String baseUrl) {
        this.baseUrl = baseUrl;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** 单行归一（null 字段原样 null——禁止补零，§12.11）。 */
    public record AppointRow(String symbol, String name, String secucode, String reportName,
                             String appointDate, String actualDate, Boolean isPublished,
                             String market, String board) {
    }

    /**
     * 按报告期取预约披露清单（reportDate 形态 yyyy-MM-dd，如 2026-06-30=中报）。
     * maxRows 护栏防全表拉取（1851 页 × 200 行量级）。失败返回 null（degraded）。
     */
    public List<AppointRow> appointDisclosure(String reportDate, int maxRows) {
        List<AppointRow> rows = new ArrayList<>();
        int page = 1;
        int totalPages = Integer.MAX_VALUE;
        try {
            while (page <= totalPages && rows.size() < maxRows) {
                String url = baseUrl + "/api/data/v1/get?reportName=RPT_PUBLIC_BS_APPOIN"
                        + "&columns=ALL&pageSize=200&pageNumber=" + page
                        + "&sortColumns=APPOINT_PUBLISH_DATE&sortTypes=1"
                        + "&filter=" + URLEncoder.encode(
                                "(REPORT_DATE='" + reportDate + "')",
                                StandardCharsets.UTF_8);
                String body = fetchPage(url);
                if (body == null) {
                    return null;   // 网络/HTTP 失败 → degraded
                }
                JsonNode root = JSON.readTree(body);
                if (!root.path("success").asBoolean(false)) {
                    // code=9201「返回数据为空」= 报告期未开放：空清单（非失败）
                    return rows;
                }
                JsonNode result = root.path("result");
                totalPages = result.path("pages").asInt(1);
                JsonNode data = result.path("data");
                if (!data.isArray() || data.isEmpty()) {
                    return rows;
                }
                for (JsonNode item : data) {
                    if (rows.size() >= maxRows) {
                        break;
                    }
                    rows.add(new AppointRow(
                            text(item, "SECURITY_CODE"), text(item, "SECURITY_NAME_ABBR"),
                            text(item, "SECUCODE"), text(item, "REPORT_TYPE_NAME"),
                            text(item, "APPOINT_PUBLISH_DATE"), text(item, "ACTUAL_PUBLISH_DATE"),
                            "1".equals(text(item, "IS_PUBLISH")),
                            text(item, "TRADE_MARKET"), text(item, "BOARD_NAME")));
                }
                page++;
            }
            return rows;
        } catch (Exception e) {
            return null;   // 解析/传输异常 → degraded（调用方如实标注）
        }
    }

    /** 可覆写传输缝（单测注入 fixture；生产真 HTTP + UA 头 + 20s 超时）。 */
    String fetchPage(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", UA)
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
            HttpResponse<String> resp =
                    http.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                return resp.body();
            }
            // 可诊断性（M71）：非 200 原样落 warn——curl 通而 Java 非 200 这类
            // 反爬/协议差异，静默 null 会饿死排障
            log.warn("fetchPage non-200 code={} url={}", resp.statusCode(), url);
            return null;
        } catch (Exception e) {
            log.warn("fetchPage error url={} e={}", url, e.toString());
            return null;
        }
    }

    // ── 个股详情三区块数据源（用户目标 2026-09-14：资金流向/最新资讯/机构持仓） ──

    public static final String PUSH2HIS_BASE = "https://push2his.eastmoney.com";
    public static final String NP_ANOTICE_BASE = "https://np-anotice-stock.eastmoney.com";
    public static final String PUSH2_BASE = "https://push2.eastmoney.com";

    /** 板块资金流行（clist f62 排行；主力净流入单位元，占比百分数）。 */
    public record BoardFlow(String name, String code, Double changePct,
                            Double mainNet, Double mainNetRatio) {}

    /**
     * 板块资金流排行·主力净流入降序（M72 面）。语义同
     * {@link #sectorFlowRank(String, int, boolean)} 的 descending 分支。
     */
    public List<BoardFlow> sectorFlowRank(String type, int limit) {
        return sectorFlowRank(type, limit, false);
    }

    /**
     * 板块资金流排行（实测留证 2026-11-22，端点契约快照）：{@code GET
     * push2.eastmoney.com/api/qt/clist/get?fid=f62&po={1|0}&pz=N&pn=1&np=1&fltt=2
     * &invt=2&fs=m:90+t:2|t:3&fields=f12,f14,f3,f62,f184}——行业板块 t:2（496
     * 板）/概念板块 t:3（554 板）；diff 行 f12=BK 代码/f14=板块名/f3=涨跌幅/
     * f62=主力净流入（元）/f184=主力净占比（百分数）。po=1 降序（净流入靠前）、
     * po=0 升序（净流出靠前，M76 午盘简报流出侧）。东财板块体系（BK），与
     * THS 板块不同源。失败/空 → null（调用方 fail-closed，ADR-0003）。
     */
    public List<BoardFlow> sectorFlowRank(String type, int limit, boolean ascending) {
        String fs = "industry".equals(type) ? "m:90+t:2"
                : "concept".equals(type) ? "m:90+t:3" : null;
        if (fs == null) {
            return null;
        }
        String url = PUSH2_BASE + "/api/qt/clist/get?fid=f62&po=" + (ascending ? "0" : "1")
                + "&pz=" + Math.max(1, limit)
                + "&pn=1&np=1&fltt=2&invt=2&fs=" + fs + "&fields=f12,f14,f3,f62,f184";
        try {
            String body = fetchPage(url);
            if (body == null) {
                return null;
            }
            JsonNode diff = JSON.readTree(body).path("data").path("diff");
            if (!diff.isArray() || diff.isEmpty()) {
                return null;
            }
            List<BoardFlow> out = new ArrayList<>();
            for (JsonNode row : diff) {
                out.add(new BoardFlow(
                        text(row, "f14"),
                        text(row, "f12"),
                        row.path("f3").isNumber() ? row.path("f3").asDouble() : null,
                        row.path("f62").isNumber() ? row.path("f62").asDouble() : null,
                        row.path("f184").isNumber() ? row.path("f184").asDouble() : null));
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 单根 1 分钟 K（klt=1；datetime 形态 "2026-11-21 09:31"；null 字段=上游缺失不补零）。 */
    public record MinuteBar(String datetime, Double open, Double close, Double high, Double low,
                            Double volume, Double amount) {
    }

    /** 最新会话分钟序列：date=会话日（由末根 bar 前缀归一，全部同日），preClose=昨收（分时基准线用）。 */
    public record MinuteSeries(String date, Double preClose, List<MinuteBar> bars) {
    }

    /**
     * 指数/个股 1 分钟 K 线·最新会话（实测留证 2026-11-22，端点契约快照）：{@code GET
     * push2his.eastmoney.com/api/qt/stock/kline/get?secid={1|0}.{code}&klt=1&fqt=1
     * &lmt=N&end=20500101&fields1=f1,f2,f3&fields2=f51,f52,f53,f54,f55,f56,f57}
     * ——klines CSV 序=f51 datetime/f52 open/f53 close/f54 high/f55 low/f56 volume
     * /f57 amount；data.prePrice=昨收。lmt 取 300 再按日期前缀分组截留**最后一个
     * 会话日**（跨日请求只回最新交易日，历史分钟不在本客户端范围）。指数与个股
     * 同构（secid 前缀 SH=1 其余=0，capitalFlow 同款约定）。失败/无数据 → null
     * （调用方 fail-closed 降级 unavailable 如实声明，不造数——ADR-0003）。
     */
    public MinuteSeries minuteKlines(String thscode, int lmt) {
        String code = thscode.contains(".") ? thscode.substring(0, thscode.indexOf('.')) : thscode;
        String prefix = thscode.endsWith(".SH") ? "1" : "0";
        String url = PUSH2HIS_BASE + "/api/qt/stock/kline/get?secid=" + prefix + "." + code
                + "&klt=1&fqt=1&lmt=" + Math.max(1, lmt) + "&end=20500101"
                + "&fields1=f1,f2,f3&fields2=f51,f52,f53,f54,f55,f56,f57";
        try {
            String body = fetchPage(url);
            if (body == null) {
                return null;
            }
            JsonNode root = JSON.readTree(body);
            JsonNode klines = root.path("data").path("klines");
            if (!klines.isArray() || klines.isEmpty()) {
                return null;
            }
            List<MinuteBar> all = new ArrayList<>();
            for (JsonNode line : klines) {
                String[] f = line.asText().split(",", -1);
                if (f.length < 7) {
                    continue;
                }
                all.add(new MinuteBar(f[0], num(f[1]), num(f[2]), num(f[3]), num(f[4]),
                        num(f[5]), num(f[6])));
            }
            if (all.isEmpty()) {
                return null;
            }
            // 按 datetime 日期前缀分组截留最后一日（跨日 lmt 只回最新会话）
            String lastDate = all.get(all.size() - 1).datetime().substring(0, 10);
            List<MinuteBar> bars = all.stream()
                    .filter(b -> b.datetime().regionMatches(0, lastDate, 0, 10))
                    .toList();
            JsonNode pre = root.path("data").path("prePrice");
            Double preClose = pre.isNumber() ? pre.asDouble() : null;
            return new MinuteSeries(lastDate, preClose, bars);
        } catch (Exception e) {
            // 可诊断性：fail-closed 返回 null，但异常原因落 warn（静默吞会饿死排障
            // ——2026-11-22 实证：直连 curl 通而后端 null，无日志无从定位）
            log.warn("minuteKlines fail thscode={} e={}", thscode, e.toString());
            return null;
        }
    }

    /** 单日资金流（单位：元；占比百分数。null 字段=上游缺失原样透传不补零）。 */
    public record FlowDay(String date, Double mainNet, Double superLargeNet, Double largeNet,
                          Double mediumNet, Double smallNet, Double mainNetRatio,
                          Double close, Double changePct) {
    }

    /**
     * 个股资金流日线（实测留证 2026-09-14，端点契约快照）：{@code GET
     * push2his.eastmoney.com/api/qt/stock/fflow/daykline/get?lmt=N&klt=101
     * &fields1=f1,f2,f3,f7&fields2=f51..f65&secid={1|0}.{code}}——klines 为 CSV
     * 串数组，fields2 序=f51 日期/f52 主力/f53 小单/f54 中单/f55 大单/f56 超大单
     * /f57 主力占比/f58-f61 各单占比/f62 收盘/f63 涨跌。自洽校验通过：
     * f52 = f55 + f56（主力=大单+超大单）。secid 前缀 SH=1 其余=0。
     * 失败/无数据 → null（调用方降级 available=false 如实标注）。
     */
    public List<FlowDay> capitalFlow(String thscode, int days) {
        String code = thscode.contains(".") ? thscode.substring(0, thscode.indexOf('.')) : thscode;
        String prefix = thscode.endsWith(".SH") ? "1" : "0";
        String url = PUSH2HIS_BASE + "/api/qt/stock/fflow/daykline/get?lmt=" + Math.max(1, days)
                + "&klt=101&fields1=f1,f2,f3,f7"
                + "&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61,f62,f63,f64,f65"
                + "&secid=" + prefix + "." + code;
        try {
            String body = fetchPage(url);
            if (body == null) {
                return null;
            }
            JsonNode root = JSON.readTree(body);
            JsonNode klines = root.path("data").path("klines");
            if (!klines.isArray() || klines.isEmpty()) {
                return null;
            }
            List<FlowDay> out = new ArrayList<>();
            for (JsonNode line : klines) {
                String[] f = line.asText().split(",", -1);
                if (f.length < 13) {
                    continue;
                }
                out.add(new FlowDay(f[0], num(f[1]), num(f[5]), num(f[4]), num(f[3]),
                        num(f[2]), num(f[6]), num(f[11]), num(f[12])));
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 单条公告/资讯（标题+公告日；art_code 供后续正文详情扩展）。 */
    public record AnnItem(String title, String noticeDate, String artCode) {
    }

    // ── 股指期货（M82；wangwang-etf IF 板块吸收件，用户授权补东财数据源）──────

    /** 股指期货实时快照（fltt=2 浮点价；null=上游缺失不补零，ADR-0003）。 */
    public record FuturesQuote(String code, String name, Double price, Double open,
                               Double high, Double low, Double prevSettle, Double changePct,
                               Double volume, Double amount, Long quotedAt) {
    }

    /**
     * 中金所期货实时快照（实测留证 2026-11-22，端点契约快照）：{@code GET
     * push2.eastmoney.com/api/qt/stock/get?secid=8.{code}&fltt=2&invt=2
     * &fields=f43,f44,f45,f46,f47,f48,f57,f58,f60,f170,f86}——市场码 8=中金所
     * （clist fs=m:8 实测 72 合约：IF当月连续=040120、IF主力合约=040130）；
     * f43 最新/f44 高/f45 低/f46 开/f47 成交量（手）/f48 成交额（元）/f60 昨收
     * （期货语义≈昨结算价）/f170 涨跌幅%/f86 行情时间戳（epoch 秒）。
     * 注意：get 面无持仓量字段（f108 实测恒 0）——持仓子面不落地。
     * 失败/无数据 → null（调用方 fail-closed，ADR-0003）。
     */
    public FuturesQuote futuresQuote(String thscode) {
        String code = thscode.contains(".") ? thscode.substring(0, thscode.indexOf('.')) : thscode;
        String url = PUSH2_BASE + "/api/qt/stock/get?secid=8." + code
                + "&fltt=2&invt=2&fields=f43,f44,f45,f46,f47,f48,f57,f58,f60,f170,f86";
        try {
            String body = fetchPage(url);
            if (body == null) {
                return null;
            }
            return parseFuturesQuote(JSON.readTree(body));
        } catch (Exception e) {
            log.warn("futuresQuote fail code={} e={}", code, e.toString());
            return null;
        }
    }

    /** futuresQuote 解析面（package-private 供契约锁测；data 缺失/f43 空 → null）。 */
    static FuturesQuote parseFuturesQuote(JsonNode root) {
        JsonNode data = root.path("data");
        if (data.isMissingNode() || data.isNull() || data.path("f43").isNull()) {
            return null;
        }
        return new FuturesQuote(
                data.path("f57").asText(null),
                data.path("f58").asText(null),
                numNode(data.get("f43")),
                numNode(data.get("f46")),
                numNode(data.get("f44")),
                numNode(data.get("f45")),
                numNode(data.get("f60")),
                numNode(data.get("f170")),
                numNode(data.get("f47")),
                numNode(data.get("f48")),
                data.path("f86").isNumber() ? data.path("f86").asLong() : null);
    }

    /** 期货日 K 行（klt=101；volume=手、amount=元；null=上游缺失不补零）。 */
    public record FuturesDay(String date, Double open, Double close, Double high, Double low,
                             Double volume, Double amount) {
    }

    /**
     * 期货日 K（M82；{@link #dailyKline} 的市场码 8 捷径，语义同彼处）。
     */
    public List<FuturesDay> futuresDaily(String thscode, int lmt) {
        String code = thscode.contains(".") ? thscode.substring(0, thscode.indexOf('.')) : thscode;
        return dailyKline("8." + code, lmt);
    }

    /**
     * 通用日 K（M83 泛化：期货/指数同一 push2his kline 通道，klt=101；secid 形态
     * {@code 8.040130}=中金所 / {@code 1.000300}=沪市指数。push2his 对单 IP 间歇
     * 断连为已知抖动面——调用方 last-good 平滑同 M72 口径）。
     * 失败/无数据 → null（ADR-0003）。
     */
    public List<FuturesDay> dailyKline(String secid, int lmt) {
        String url = PUSH2HIS_BASE + "/api/qt/stock/kline/get?secid=" + secid
                + "&klt=101&fqt=1&lmt=" + Math.max(1, lmt) + "&end=20500101"
                + "&fields1=f1,f2,f3&fields2=f51,f52,f53,f54,f55,f56,f57";
        try {
            String body = fetchPage(url);
            if (body == null) {
                return null;
            }
            return parseFuturesDaily(JSON.readTree(body));
        } catch (Exception e) {
            log.warn("dailyKline fail secid={} e={}", secid, e.toString());
            return null;
        }
    }

    /** dailyKline 解析面（package-private 供契约锁测；空 klines → null）。 */
    static List<FuturesDay> parseFuturesDaily(JsonNode root) {
        JsonNode klines = root.path("data").path("klines");
        if (!klines.isArray() || klines.isEmpty()) {
            return null;
        }
        List<FuturesDay> out = new ArrayList<>();
        for (JsonNode line : klines) {
            String[] f = line.asText().split(",", -1);
            if (f.length < 7) {
                continue;
            }
            out.add(new FuturesDay(f[0], num(f[1]), num(f[2]), num(f[3]), num(f[4]),
                    num(f[5]), num(f[6])));
        }
        return out.isEmpty() ? null : out;
    }

    /** 数值节点解析（缺失/非数 → null，不补零）。 */
    private static Double numNode(JsonNode node) {
        return node != null && node.isNumber() ? node.asDouble() : null;
    }

    /** 指数实时快照（基差分母用——M82 IF 基差 = IF主力 − 沪深300 实时）。 */
    public record IndexRealtime(String code, Double price, Double prevSettle,
                                Double changePct, Long quotedAt) {
    }

    /**
     * 任意东财 secid 实时快照（push2 get，fltt=2 浮点价）：指数 secid 形态
     * {@code 1.000300}（SH=1）/ {@code 0.399001}（SZ=0）。失败/无数据 → null。
     */
    public IndexRealtime indexRealtime(String secid) {
        String url = PUSH2_BASE + "/api/qt/stock/get?secid=" + secid
                + "&fltt=2&invt=2&fields=f43,f57,f60,f170,f86";
        try {
            String body = fetchPage(url);
            if (body == null) {
                return null;
            }
            return parseIndexRealtime(JSON.readTree(body));
        } catch (Exception e) {
            log.warn("indexRealtime fail secid={} e={}", secid, e.toString());
            return null;
        }
    }

    /** indexRealtime 解析面（package-private 供契约锁测）。 */
    static IndexRealtime parseIndexRealtime(JsonNode root) {
        JsonNode data = root.path("data");
        if (data.isMissingNode() || data.isNull() || data.path("f43").isNull()) {
            return null;
        }
        return new IndexRealtime(
                data.path("f57").asText(null),
                numNode(data.get("f43")),
                numNode(data.get("f60")),
                numNode(data.get("f170")),
                data.path("f86").isNumber() ? data.path("f86").asLong() : null);
    }

    /**
     * 个股公告列表（实测留证 2026-09-14）：{@code GET np-anotice-stock.
     * eastmoney.com/api/security/ann?sr=-1&page_size=N&page_index=1&ann_type=A
     * &client_source=web&stock_list={6位代码}&f_node=0&s_node=0}——data.list[]
     * 携 title/notice_date（"2026-08-15 00:00:00" 形态，取日期段）/art_code。
     * 失败/空 → null（调用方降级）。
     */
    public List<AnnItem> announcements(String thscode, int size) {
        String code = thscode.contains(".") ? thscode.substring(0, thscode.indexOf('.')) : thscode;
        String url = NP_ANOTICE_BASE + "/api/security/ann?sr=-1&page_size=" + Math.max(1, size)
                + "&page_index=1&ann_type=A&client_source=web&stock_list=" + code
                + "&f_node=0&s_node=0";
        try {
            String body = fetchPage(url);
            if (body == null) {
                return null;
            }
            JsonNode list = JSON.readTree(body).path("data").path("list");
            if (!list.isArray() || list.isEmpty()) {
                return null;
            }
            List<AnnItem> out = new ArrayList<>();
            for (JsonNode item : list) {
                String title = text(item, "title");
                if (title == null || title.isBlank()) {
                    continue;
                }
                out.add(new AnnItem(title, text(item, "notice_date"), text(item, "art_code")));
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 单条机构持仓（十大流通股东中的机构；占比为占流通股百分数）。 */
    public record OrgHolder(String name, String orgType, Double freeRatioPct,
                            Double holdValue, String changeType, String reportDate) {
    }

    /**
     * 机构持仓（十大流通股东中的机构明细，实测留证 2026-09-14）：
     * datacenter RPT_MAIN_ORGHOLDDETAIL——filter=(SECURITY_CODE="600519")
     * +sortColumns=REPORT_DATE&sortTypes=-1（END_DATE 列不存在实测 9501）。
     * 每行携 HOLDER_NAME/F9_ORGTYPE_NAME（基金/一般法人/QFII…）/FREESHARES_RATIO
     * （占流通股**百分数**）/HOLD_VALUE（持股市值元）/FSR_RATE_CHANGE（环比增减，
     * 百分数）/REPORT_DATE。取最新报告期一行集合并滤除自然人（空类型亦滤）。
     * 失败 → null；该股无机构持仓记录 → 空清单（非失败）。
     */
    public List<OrgHolder> orgHoldings(String thscode) {
        String code = thscode.contains(".") ? thscode.substring(0, thscode.indexOf('.')) : thscode;
        try {
            // 第一步：按 REPORT_DATE 倒序取 1 行 → 最新报告期（大股东与基金同期；
            // 不分期拉全会在 200 行分页处截掉占比头部的一般法人——实测教训）
            String probeUrl = baseUrl + "/api/data/v1/get?reportName=RPT_MAIN_ORGHOLDDETAIL"
                    + "&columns=REPORT_DATE&pageSize=1&pageNumber=1"
                    + "&filter=" + URLEncoder.encode(
                            "(SECURITY_CODE=\"" + code + "\")",
                            StandardCharsets.UTF_8)
                    + "&sortColumns=REPORT_DATE&sortTypes=-1";
            String probe = fetchPage(probeUrl);
            if (probe == null) {
                return null;
            }
            JsonNode probeRoot = JSON.readTree(probe);
            JsonNode probeData = probeRoot.path("result").path("data");
            if (!probeRoot.path("success").asBoolean(false)
                    || !probeData.isArray() || probeData.isEmpty()) {
                return List.of();   // 无记录（非失败）
            }
            String latest = probeData.get(0).path("REPORT_DATE").asText("");
            if (latest.isBlank()) {
                return List.of();
            }
            // 第二步：带报告期 filter 拉该期全量（一页 500 行足够十大流通明细）
            String url = baseUrl + "/api/data/v1/get?reportName=RPT_MAIN_ORGHOLDDETAIL"
                    + "&columns=ALL&pageSize=500&pageNumber=1"
                    + "&filter=" + URLEncoder.encode(
                            "(SECURITY_CODE=\"" + code + "\")(REPORT_DATE='" + latest + "')",
                            StandardCharsets.UTF_8);
            String body = fetchPage(url);
            if (body == null) {
                return null;
            }
            JsonNode root = JSON.readTree(body);
            if (!root.path("success").asBoolean(false)) {
                return null;   // 9501 类（报表/列错）按降级处理
            }
            JsonNode data = root.path("result").path("data");
            if (!data.isArray() || data.isEmpty()) {
                return List.of();
            }
            String dateOnly = latest.substring(0, Math.min(10, latest.length()));
            List<OrgHolder> out = new ArrayList<>();
            for (JsonNode item : data) {
                String orgType = text(item, "F9_ORGTYPE_NAME");
                if (orgType == null || orgType.isBlank() || orgType.contains("自然")) {
                    continue;   // 机构持仓口径：滤除自然人股东
                }
                out.add(new OrgHolder(
                        text(item, "HOLDER_NAME"), orgType,
                        item.path("FREESHARES_RATIO").isNumber()
                                ? item.path("FREESHARES_RATIO").asDouble() : null,
                        item.path("HOLD_VALUE").isNumber()
                                ? item.path("HOLD_VALUE").asDouble() : null,
                        text(item, "CHANGE_TYPE"), dateOnly));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** CSV 字段 → Double（""/"-"/非数字 → null，不补零）。 */
    private static Double num(String raw) {
        if (raw == null || raw.isBlank() || "-".equals(raw)) {
            return null;
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String text(JsonNode item, String field) {
        JsonNode node = item.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        String raw = node.asText();
        // 日期时间字段取日期段（2026-07-16 00:00:00 → 2026-07-16）
        return raw.length() > 10 && raw.charAt(10) == ' ' ? raw.substring(0, 10) : raw;
    }
}
