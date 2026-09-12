package com.cosine.stock.app.fund;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.common.TtlMemo;
import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.client.exception.FundErrors;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoFundClient;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 基金查询执行器（§10.11 基金 MVP，endpoints-fund.md §1/§3/§6）：基金资料、
 * 净值历史、场内快照三面。workbench 查询面（ADR-0009）：数据即时查 + TTL 内存
 * 缓存（{@link TtlMemo.Keyed}，C6 组件——资料 15min/净值 300s/快照 60s，资料
 * 慢变、净值日频、快照盘中最易变）。
 *
 * <p>降级（M7/heatmap 模式）：无 fuyao 密钥 / 上游失败 / 3002 未就绪 /
 * 3001 未找到 / 3004 该基金类型不支持 → {@code degraded=true + note}，<b>绝不抛
 * 5xx</b>（上游侧语义如实进 note；参数非法仍 fail-closed 400=FundErrors，校验
 * 在解析期完成）。缓存含降级结果（同 key 整个 TTL 至多一次上游调用，负缓存防
 * 重试风暴——AnomalyReasonExe 同语义）。
 *
 * <p><b>fund_type 解析（MVP 简化，如实声明）</b>：契约要求 fund_type+thscode
 * 共同定位基金，消歧正道是先查元信息 asset_type（§公共参数避错要点：不要仅凭
 * 后缀猜）——元信息端点不在 MVP 三端点内，故采用显式 type 参数 + 后缀规则：
 * type=otc/exchange/reits 显式给定则用之；否则 .OF→otc、.SH/.SZ/.BJ→exchange；
 * 裸 6 位代码按 exchange 处理并以 5→.SH / 1→.SZ 推导后缀（场外基金请传
 * type=otc 或完整 .OF 代码）。推导失败 fail-closed 400（不瞎猜）。
 *
 * <p><b>净值区间护栏（如实声明）</b>：上游 range 是固定枚举（week…fyear），
 * <b>不是自然日期区间</b>——页面 days 参数就近映射枚举（≤7→week … >1095→fyear），
 * 1..1826 天（约 5 年）fail-closed 护栏，越界 400。
 *
 * <p>响应投影只取页面所需字段（record + {@code @JsonProperty} snake——Jackson3
 * 按 accessor 名序列化 record，不加注解会输出 camelCase 偏离契约，heatmap 同款
 * 在案教训）；null=未披露原样透传（零编造，不补零）。
 */
@Component
public class FundQryExe {

    private static final Logger log = LoggerFactory.getLogger(FundQryExe.class);

    /** code 合法形态：6 位数字 + 可选 .SH/.SZ/.BJ/.OF 后缀（大小写不敏感）。 */
    private static final Pattern CODE_RE = Pattern.compile("^\\d{6}(\\.(SH|SZ|BJ|OF))?$");

    /** days 护栏（约 5 年上限——上游最长枚举 fyear≈5 年）。 */
    public static final int MIN_DAYS = 1;
    public static final int MAX_DAYS = 1826;

    /** 净值投影固定 nav_type（unit+adj 双列，未返回列如实 null）。 */
    static final String NAV_TYPE = "unit,adj";

    private final FuyaoFundClient fund;
    private final FuyaoKeyResolver fuyaoKeys;
    private final TtlMemo.Keyed<String, FundView<ProfileView>> profileMemo;
    private final TtlMemo.Keyed<String, FundView<NavView>> navMemo;
    private final TtlMemo.Keyed<String, FundView<SnapshotRow>> snapshotMemo;
    private final TtlMemo.Keyed<String, FundView<HoldingsView>> holdingsMemo;

    @Autowired
    public FundQryExe(FuyaoFundClient fund,
                      FuyaoKeyResolver fuyaoKeys,
                      @Value("${app.fund.profile-cache-ttl-sec:900}") long profileTtlSec,
                      @Value("${app.fund.nav-cache-ttl-sec:300}") long navTtlSec,
                      @Value("${app.fund.snapshot-cache-ttl-sec:60}") long snapshotTtlSec,
        @Value("${app.fund.holdings-cache-ttl-sec:3600}") long holdingsTtlSec,
                      Clock clock) {
        this.fund = fund;
        this.fuyaoKeys = fuyaoKeys;
        this.profileMemo = new TtlMemo.Keyed<>(profileTtlSec * 1000L, clock);
        this.navMemo = new TtlMemo.Keyed<>(navTtlSec * 1000L, clock);
        this.snapshotMemo = new TtlMemo.Keyed<>(snapshotTtlSec * 1000L, clock);
        this.holdingsMemo = new TtlMemo.Keyed<>(holdingsTtlSec * 1000L, clock);
    }

    // ---------------- 基金引用解析（fail-closed 校验面） ----------------

    /** 解析后的基金引用（thscode 带后缀大写 + fund_type wire 值）。 */
    public record FundRef(String thscode, String fundType) {
    }

    /**
     * code+type → FundRef（非法即 BizException FUND-001，controller 400 面）。
     * 规则见类注释 fund_type 解析节。
     */
    public static FundRef resolve(String code, String type) {
        if (code == null || code.isBlank()) {
            throw FundErrors.codeRequired();
        }
        String normalized = code.trim().toUpperCase(Locale.ROOT);
        if (!CODE_RE.matcher(normalized).matches()) {
            throw FundErrors.codeInvalid(code);
        }
        String fundType = normalizeType(type);
        int dot = normalized.indexOf('.');
        String ticker = dot < 0 ? normalized : normalized.substring(0, dot);
        String suffix = dot < 0 ? "" : normalized.substring(dot);
        if (fundType == null) {
            fundType = switch (suffix) {
                case ".OF" -> FuyaoFundClient.FundType.OTC.wire();
                case ".SH", ".SZ", ".BJ" -> FuyaoFundClient.FundType.EXCHANGE.wire();
                default -> null;
            };
        }
        if (suffix.isEmpty()) {
            if (FuyaoFundClient.FundType.OTC.wire().equals(fundType)) {
                suffix = ".OF";   // 显式场外类型：裸代码直接挂 .OF
            } else {
                // 裸代码：exchange/reits 域按首位推导（5→.SH / 1→.SZ）
                suffix = switch (ticker.charAt(0)) {
                    case '5' -> ".SH";
                    case '1' -> ".SZ";
                    default -> "";
                };
                if (suffix.isEmpty()) {
                    throw FundErrors.suffixUnresolvable(code);
                }
            }
        }
        if (fundType == null) {
            fundType = FuyaoFundClient.FundType.EXCHANGE.wire();
        }
        return new FundRef(ticker + suffix, fundType);
    }

    /** type 参数归一化（null/空白 → null=按后缀推导；非法 → 400）。 */
    public static String normalizeType(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        String normalized = type.trim().toLowerCase(Locale.ROOT);
        for (FuyaoFundClient.FundType t : FuyaoFundClient.FundType.values()) {
            if (t.wire().equals(normalized)) {
                return normalized;
            }
        }
        throw FundErrors.typeInvalid(type);
    }

    /** days（天）→ 上游 range 固定枚举就近映射（越界 400，护栏见类注释）。 */
    public static String rangeOfDays(int days) {
        if (days < MIN_DAYS || days > MAX_DAYS) {
            throw FundErrors.daysInvalid(String.valueOf(days), MIN_DAYS, MAX_DAYS);
        }
        if (days <= 7) {
            return "week";
        }
        if (days <= 31) {
            return "month";
        }
        if (days <= 92) {
            return "tmonth";
        }
        if (days <= 186) {
            return "hyear";
        }
        if (days <= 366) {
            return "year";
        }
        if (days <= 730) {
            return "twoyear";
        }
        if (days <= 1095) {
            return "tyear";
        }
        return "fyear";
    }

    // ---------------- 投影（snake via @JsonProperty；null=未披露不补零） ----

    /** 基金经理行（manager_info[] 投影子集）。 */
    public record ManagerView(@JsonProperty("manager_name") String managerName,
                              @JsonProperty("tenure_return_pct") Double tenureReturnPct,
                              @JsonProperty("tenure_days") Long tenureDays) {
    }

    /** 基金资料投影（页面资料卡：名称/类型/经理/规模 + 最新单位净值）。 */
    public record ProfileView(String thscode, String ticker,
                              @JsonProperty("fund_name") String fundName,
                              @JsonProperty("estab_date_ms") Long estabDateMs,
                              @JsonProperty("mgmt_name") String mgmtName,
                              @JsonProperty("manager_name") String managerName,
                              @JsonProperty("fund_scale") Double fundScale,
                              @JsonProperty("unit_nav") Double unitNav,
                              List<ManagerView> managers) {
    }

    /**
     * 单个净值点（unit/adj 未返回列如实 null，不补零）。nav_date 上游实测为
     * 毫秒 Unix 时间戳（契约未标注类型）——归一为 CN 日历日 YYYY-MM-DD；
     * 文本形态防御性原样透传。
     */
    public record NavPoint(@JsonProperty("nav_date") String navDate,
                           @JsonProperty("unit_nav") Double unitNav,
                           @JsonProperty("adj_nav") Double adjNav) {
    }

    /** 净值历史投影（points 上游原序返回）。 */
    public record NavView(@JsonProperty("thscode") String thscode,
                          @JsonProperty("range") String range,
                          List<NavPoint> points) {
    }

    /** 定期披露重仓股行（hold_ratio 百分数原值 8.88=8.88%；publish 毫秒原样）。 */
    public record HoldingRow(@JsonProperty("stock_name") String stockName,
                             @JsonProperty("thscode") String thscode,
                             @JsonProperty("hold_ratio") Double holdRatio,
                             @JsonProperty("security_market_value_rate_pct") Double marketValueRatePct,
                             @JsonProperty("period_increase_rate_pct") Double periodIncreasePct,
                             @JsonProperty("investment_rank") Integer investmentRank,
                             @JsonProperty("publish_date_ms") Long publishDateMs) {
    }

    /** 持仓详情投影（定期披露口径非实时组合；汇总面未披露如实 null）。 */
    public record HoldingsView(@JsonProperty("thscode") String thscode,
                               @JsonProperty("total_stock_ratio_pct") Double totalStockRatioPct,
                               @JsonProperty("main_industry") String mainIndustry,
                               @JsonProperty("concentration_ratio") Double concentrationRatio,
                               @JsonProperty("publish_date_ms") Long publishDateMs,
                               @JsonProperty("rows") List<HoldingRow> rows) {
    }

    /** 场内快照投影（endpoints-fund.md §6 item[] 字段子集，红涨绿跌数据面）。 */
    public record SnapshotRow(String thscode, String ticker,
                              @JsonProperty("last_price") Double lastPrice,
                              @JsonProperty("open_price") Double openPrice,
                              @JsonProperty("high_price") Double highPrice,
                              @JsonProperty("low_price") Double lowPrice,
                              @JsonProperty("prev_price") Double prevPrice,
                              @JsonProperty("price_change") Double priceChange,
                              @JsonProperty("price_change_ratio_pct") Double priceChangeRatioPct,
                              @JsonProperty("volume") Long volume,
                              @JsonProperty("turnover") Double turnover,
                              @JsonProperty("turnover_ratio_pct") Double turnoverRatioPct) {
    }

    // ---------------- 查询面（degraded 语义：200 + degraded=true，无 5xx） ----

    /** 基金资料（15min TTL 内直返）。 */
    public FundView<ProfileView> profile(String code, String type) {
        FundRef ref = resolve(code, type);
        return profileMemo.get(ref.thscode() + "|" + ref.fundType(), k -> loadProfile(ref));
    }

    /** 净值历史（days→range 就近映射；300s TTL 内直返）。 */
    public FundView<NavView> nav(String code, int days, String type) {
        FundRef ref = resolve(code, type);
        String range = rangeOfDays(days);
        return navMemo.get(ref.thscode() + "|" + ref.fundType() + "|" + range,
                k -> loadNav(ref, range));
    }

    /** 场内快照（60s TTL 内直返；场外基金 3004 → degraded 如实）。 */
    public FundView<SnapshotRow> snapshot(String code, String type) {
        FundRef ref = resolve(code, type);
        return snapshotMemo.get(ref.thscode() + "|" + ref.fundType(), k -> loadSnapshot(ref));
    }

    /**
     * 定期披露重仓股（endpoints-fund.md §2；3600s TTL——披露低频更新）。
     * 3002 暂无披露 → degraded note「披露口径」如实，不造相近基金持仓。
     */
    public FundView<HoldingsView> holdings(String code, String type) {
        FundRef ref = resolve(code, type);
        return holdingsMemo.get(ref.thscode() + "|" + ref.fundType(), k -> loadHoldings(ref));
    }

    // ------------------------------------------------------------ 内部

    /** 聚合视图：degraded 标记 + note + 数据体（降级时 body 为 null）。 */
    public record FundView<V>(boolean degraded, String code, String thscode,
                              String fundType, String note, V body) {
    }

    private FundView<ProfileView> loadProfile(FundRef ref) {
        Optional<String> key = requireKey();
        if (key.isEmpty()) {
            return degraded(ref, "未配置 fuyao 密钥（用户/系统通道均无）——基金资料降级空态（配置后自动恢复）");
        }
        try {
            Optional<JsonNode> data = fund.profileDetail(key.get(),
                    FuyaoFundClient.FundType.valueOf(ref.fundType().toUpperCase(Locale.ROOT)),
                    ref.thscode());
            if (data.isEmpty()) {
                return degraded(ref, "上游基金资料未就绪（3002）——稍后重试");
            }
            JsonNode item = firstItem(data.get());
            if (item == null) {
                return degraded(ref, "上游未返回基金资料行（3001 未找到对应基金？请核对代码与类型）");
            }
            ProfileView profile = new ProfileView(
                    textOrNull(item, "thscode"),
                    textOrNull(item, "ticker"),
                    textOrNull(item, "fund_name"),
                    longOrNull(item, "estab_date"),
                    textOrNull(item, "mgmt_name"),
                    textOrNull(item, "manager_name"),
                    doubleOrNull(item, "fund_scale"),
                    doubleOrNull(item, "unit_nav"),
                    managers(item.get("manager_info")));
            log.info("fund profile loaded: {} ({})", ref.thscode(), ref.fundType());
            return new FundView<>(false, ref.thscode(), ref.thscode(), ref.fundType(), null, profile);
        } catch (FuyaoException e) {
            return degraded(ref, "上游基金资料查询失败（code=" + e.upstreamCode() + "）：" + upstreamHint(e));
        } catch (RuntimeException e) {
            log.warn("fund profile degraded: {}", ref.thscode(), e);
            return degraded(ref, "上游调用失败：" + e.getMessage() + "——降级空态");
        }
    }

    private FundView<HoldingsView> loadHoldings(FundRef ref) {
        Optional<String> key = requireKey();
        if (key.isEmpty()) {
            return degraded(ref, "未配置 fuyao 密钥（用户/系统通道均无）——持仓详情降级空态（配置后自动恢复）");
        }
        try {
            Optional<JsonNode> data = fund.portfolioHoldings(key.get(),
                    FuyaoFundClient.FundType.valueOf(ref.fundType().toUpperCase(Locale.ROOT)),
                    ref.thscode());
            if (data.isEmpty()) {
                return degraded(ref, "该基金暂无可用披露持仓（3002）——定期披露未生成，不以相近基金替代");
            }
            JsonNode node = data.get();
            JsonNode item = node.path("item");
            List<HoldingRow> rows = new ArrayList<>();
            long latestPublish = 0L;
            if (item.isArray()) {
                for (JsonNode h : item) {
                    String name = textOrNull(h, "stock_name");
                    if (name == null || name.isBlank()) {
                        continue;   // 无名行不进投影
                    }
                    long publish = h.path("publish_date_ms").asLong(0L);
                    if (publish > latestPublish) {
                        latestPublish = publish;
                    }
                    rows.add(new HoldingRow(name,
                            textOrNull(h, "thscode"),
                            doubleOrNull(h, "hold_ratio"),
                            doubleOrNull(h, "security_market_value_rate_pct"),
                            doubleOrNull(h, "period_increase_rate_pct"),
                            h.path("investment_rank").asInt(0) > 0 ? h.path("investment_rank").asInt() : null,
                            publish));
                }
            }
            if (rows.isEmpty()) {
                return degraded(ref, "披露持仓行集为空——定期披露未生成");
            }
            HoldingsView view = new HoldingsView(
                    textOrNull(node, "thscode") == null ? ref.thscode() : textOrNull(node, "thscode"),
                    doubleOrNull(node, "total_stock_ratio_pct"),
                    textOrNull(node, "main_industry"),
                    doubleOrNull(node, "concentration_ratio"),
                    latestPublish == 0L ? null : latestPublish,
                    rows);
            log.info("fund holdings loaded: {} rows={} publish={}", ref.thscode(), rows.size(), latestPublish);
            return new FundView<>(false, ref.thscode(), ref.thscode(), ref.fundType(), null, view);
        } catch (FuyaoException e) {
            return degraded(ref, "上游持仓查询失败（code=" + e.upstreamCode() + "）：" + upstreamHint(e));
        } catch (RuntimeException e) {
            log.warn("fund holdings degraded: {}", ref.thscode(), e);
            return degraded(ref, "上游调用失败：" + e.getMessage() + "——降级空态");
        }
    }

    private FundView<NavView> loadNav(FundRef ref, String range) {
        Optional<String> key = requireKey();
        if (key.isEmpty()) {
            return degraded(ref, "未配置 fuyao 密钥（用户/系统通道均无）——净值历史降级空态（配置后自动恢复）");
        }
        try {
            Optional<JsonNode> data = fund.nav(key.get(),
                    FuyaoFundClient.FundType.valueOf(ref.fundType().toUpperCase(Locale.ROOT)),
                    ref.thscode(), range, NAV_TYPE);
            if (data.isEmpty()) {
                return degraded(ref, "上游净值数据未就绪（3002）——稍后重试");
            }
            List<NavPoint> points = new ArrayList<>();
            for (JsonNode row : data.get().path("item")) {
                points.add(new NavPoint(navDateText(row),
                        doubleOrNull(row, "unit_nav"), doubleOrNull(row, "adj_nav")));
            }
            NavView view = new NavView(ref.thscode(), range, List.copyOf(points));
            log.info("fund nav loaded: {} range={} points={}", ref.thscode(), range, points.size());
            return new FundView<>(false, ref.thscode(), ref.thscode(), ref.fundType(), null, view);
        } catch (FuyaoException e) {
            return degraded(ref, "上游净值查询失败（code=" + e.upstreamCode() + "）：" + upstreamHint(e));
        } catch (RuntimeException e) {
            log.warn("fund nav degraded: {}", ref.thscode(), e);
            return degraded(ref, "上游调用失败：" + e.getMessage() + "——降级空态");
        }
    }

    private FundView<SnapshotRow> loadSnapshot(FundRef ref) {
        Optional<String> key = requireKey();
        if (key.isEmpty()) {
            return degraded(ref, "未配置 fuyao 密钥（用户/系统通道均无）——场内快照降级空态（配置后自动恢复）");
        }
        try {
            Optional<JsonNode> data = fund.marketSnapshot(key.get(), ref.thscode());
            if (data.isEmpty()) {
                return degraded(ref, "上游场内快照未就绪（3002）——稍后重试");
            }
            JsonNode item = firstItem(data.get());
            if (item == null) {
                return degraded(ref, "上游未返回场内快照行——非场内基金或无行情");
            }
            SnapshotRow row = new SnapshotRow(
                    textOrNull(item, "thscode"),
                    textOrNull(item, "ticker"),
                    doubleOrNull(item, "last_price"),
                    doubleOrNull(item, "open_price"),
                    doubleOrNull(item, "high_price"),
                    doubleOrNull(item, "low_price"),
                    doubleOrNull(item, "prev_price"),
                    doubleOrNull(item, "price_change"),
                    doubleOrNull(item, "price_change_ratio_pct"),
                    longOrNull(item, "volume"),
                    doubleOrNull(item, "turnover"),
                    doubleOrNull(item, "turnover_ratio_pct"));
            log.info("fund snapshot loaded: {}", ref.thscode());
            return new FundView<>(false, ref.thscode(), ref.thscode(), ref.fundType(), null, row);
        } catch (FuyaoException e) {
            // 3004（场外/REITs 无场内行情）→ 如实降级 note，不抛 5xx 不重试
            return degraded(ref, "上游场内快照查询失败（code=" + e.upstreamCode() + "）：" + upstreamHint(e));
        } catch (RuntimeException e) {
            log.warn("fund snapshot degraded: {}", ref.thscode(), e);
            return degraded(ref, "上游调用失败：" + e.getMessage() + "——降级空态");
        }
    }

    /** manager_info[] → ManagerView（缺/畸形如实空清单，不补造）。 */
    private static List<ManagerView> managers(JsonNode managerInfo) {
        if (managerInfo == null || !managerInfo.isArray()) {
            return List.of();
        }
        List<ManagerView> out = new ArrayList<>();
        for (JsonNode m : managerInfo) {
            String name = textOrNull(m, "manager_name");
            if (name == null || name.isBlank()) {
                continue;   // 无名经理行不进投影（不造「未知经理」）
            }
            out.add(new ManagerView(name,
                    doubleOrNull(m, "tenure_return_pct"), longOrNull(m, "tenure_days")));
        }
        return List.copyOf(out);
    }

    /** 单基金端点取 item 首行（data={timestamp, item[]}；空集/异形 → null）。 */
    private static JsonNode firstItem(JsonNode data) {
        JsonNode item = data.path("item");
        return item.isArray() && item.size() > 0 ? item.get(0) : null;
    }

    /**
     * nav_date 归一：毫秒 Unix 时间戳 → CN 日历日 YYYY-MM-DD（真实上游实测形态，
     * 契约文档未标注类型——2026-09-09 留证：1786377600000）；文本形态防御性
     * 原样透传；缺失如实 null。
     */
    static String navDateText(JsonNode row) {
        JsonNode v = row.get("nav_date");
        if (v == null || v.isNull()) {
            return null;
        }
        if (v.isNumber()) {
            return Instant.ofEpochMilli(v.asLong())
                    .atZone(MarketSessions.CN_TZ).toLocalDate().toString();
        }
        return v.asText();
    }

    private Optional<String> requireKey() {
        return fuyaoKeys.resolveForCurrentUser().optional();
    }

    /** 上游侧语义提示（3001/3004 契约语义如实转写；其余原文透传）。 */
    private static String upstreamHint(FuyaoException e) {
        return switch (e.upstreamCode()) {
            case 3001 -> "未找到对应基金，请核对代码与类型（type=otc/exchange/reits）";
            case 3004 -> "该基金类型不支持该能力（场外基金/REITs 无场内行情），不重试";
            default -> e.getMessage();
        };
    }

    private static <V> FundView<V> degraded(FundRef ref, String note) {
        return new FundView<>(true, ref.thscode(), ref.thscode(), ref.fundType(), note, null);
    }

    // ---------------- JsonNode 取值（null=未披露原样透传，不补零） ----

    static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    static Double doubleOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() || !v.isNumber() ? null : v.asDouble();
    }

    static Long longOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() || !v.isNumber() ? null : v.asLong();
    }

    /** 顶层响应键序（controller 裸投影复用；防 LinkedHashMap 键序漂移双写）。 */
    public static Map<String, Object> toPayload(FundView<?> view, String bodyKey, Object body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("degraded", view.degraded());
        resp.put("code", view.code());
        resp.put("thscode", view.thscode());
        resp.put("fund_type", view.fundType());
        resp.put("note", view.note());
        resp.put(bodyKey, body);
        return resp;
    }
}
