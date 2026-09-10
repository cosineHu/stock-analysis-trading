package com.cosine.stock.infrastructure.provider.eastmoney;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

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
                        + "&filter=" + java.net.URLEncoder.encode(
                                "(REPORT_DATE='" + reportDate + "')",
                                java.nio.charset.StandardCharsets.UTF_8);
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
            return resp.statusCode() == 200 ? resp.body() : null;
        } catch (Exception e) {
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
