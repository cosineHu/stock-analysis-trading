package com.cosine.stock.infrastructure.provider.tencent;

import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 腾讯行情公开端点客户端（M71——用户授权补充数据源：腾讯/东财）。当前仅
 * 分时备用源：{@code GET https://web.ifzq.gtimg.cn/appstock/app/minute/query
 * ?code={sh|sz}{code}}——{@code data.<code>.data.data[]} 为「HHMM 价格 累计量
 * 累计额」串数组（1 分钟粒度，首根 0930 末根 1500），{@code data.<code>.data.
 * date} 为会话日（"20261120"），{@code data.<code>.qt.<code>[4]} 为昨收。
 *
 * <p>定位：东财 push2his 的<b>分时备用源</b>（东财对单 IP 间歇断连/限频——
 * 2026-11-22 实证 {@code header parser received no bytes}，腾讯源同刻 200）。
 * MinuteSeries 形状复用东财记录（分时价点语义：仅 close 有值，open/high/low/
 * volume/amount 为 null——腾讯分时只给逐分钟价点，不造 OHLC）。失败/空 →
 * null（调用方 fail-closed，ADR-0003）。
 */
@Component
public class TencentClient {

    public static final String DEFAULT_BASE_URL = "https://web.ifzq.gtimg.cn";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String baseUrl;
    private final HttpClient http;

    public TencentClient() {
        this(DEFAULT_BASE_URL);
    }

    public TencentClient(String baseUrl) {
        this.baseUrl = baseUrl;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** 指数/个股分时·最新会话（腾讯口径）；仅 SH/SZ（BJ 未验证不臆造），失败/空 → null。 */
    public EastmoneyClient.MinuteSeries minuteTrends(String thscode) {
        String code = thscode.contains(".") ? thscode.substring(0, thscode.indexOf('.')) : thscode;
        String prefix;
        if (thscode.endsWith(".SH")) {
            prefix = "sh";
        } else if (thscode.endsWith(".SZ")) {
            prefix = "sz";
        } else {
            return null;
        }
        String url = baseUrl + "/appstock/app/minute/query?code=" + prefix + code;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) QuantWorkbench/0.1")
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
            HttpResponse<String> resp =
                    http.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return null;
            }
            JsonNode root = JSON.readTree(resp.body());
            JsonNode node = root.path("data").path(prefix + code);
            JsonNode dataArr = node.path("data").path("data");
            if (!dataArr.isArray() || dataArr.isEmpty()) {
                return null;
            }
            String dateRaw = node.path("data").path("date").asText("");
            if (dateRaw.length() != 8) {
                return null;
            }
            String date = dateRaw.substring(0, 4) + "-" + dateRaw.substring(4, 6) + "-"
                    + dateRaw.substring(6, 8);
            List<EastmoneyClient.MinuteBar> bars = new ArrayList<>();
            for (JsonNode line : dataArr) {
                String[] f = line.asText().split(" ");
                if (f.length < 2) {
                    continue;
                }
                Double price = parse(f[1]);
                if (price == null || f[0].length() != 4) {
                    continue;
                }
                String hhmm = f[0].substring(0, 2) + ":" + f[0].substring(2, 4);
                // 分时价点：仅 close 有值（腾讯不逐根给 OHLC，不造其余列）
                bars.add(new EastmoneyClient.MinuteBar(date + " " + hhmm, null, price, null,
                        null, null, null));
            }
            if (bars.isEmpty()) {
                return null;
            }
            Double preClose = null;
            JsonNode qtArr = node.path("qt").path(prefix + code);
            if (qtArr.isArray() && qtArr.size() > 4) {
                preClose = parse(qtArr.get(4).asText(""));
            }
            return new EastmoneyClient.MinuteSeries(date, preClose, bars);
        } catch (Exception e) {
            return null;
        }
    }

    private static Double parse(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            double v = Double.parseDouble(s);
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ── 隔夜外盘（M74 盘前简报数据源；用户授权补腾讯数据源）──────────────

    /** 美股指数快照（price/prevClose/涨跌幅%；quotedAt=上游行情时间戳原样）。 */
    public record OverseasIndex(String code, String name, Double price, Double prevClose,
                                Double changePct, String quotedAt) {}

    /** 美股指数请求清单（M74 固定三只：道指/纳指/标普）。 */
    public static final List<String> OVERSEAS_CODES = List.of("usDJI", "usIXIC", "usINX");

    /**
     * 隔夜美股指数（实测留证 2026-11-22，端点契约快照）：{@code GET
     * qt.gtimg.cn/q=usDJI,usIXIC,usINX}——GBK 编码；每条
     * {@code v_usXXX="200~名称~.DJI~最新~昨收~今开~...~时间戳~涨跌额~涨跌幅%~最高~最低~USD~..."}
     * （字段序 1=名称/2=代码/3=最新价/4=昨收/30=行情时间/32=涨跌幅%）。
     * 失败/解析空 → null（调用方 fail-closed——盘前简报无外盘段时报 error 如实）。
     */
    public List<OverseasIndex> overseasQuotes() {
        String url = "https://qt.gtimg.cn/q=" + String.join(",", OVERSEAS_CODES);
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) QuantWorkbench/0.1")
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp =
                    http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) {
                return null;
            }
            // 腾讯行情为 GBK 编码（UTF-8 直解会乱码——实测）
            return parseOverseas(new String(resp.body(), java.nio.charset.Charset.forName("GBK")));
        } catch (Exception e) {
            return null;
        }
    }

    /** 响应体解析（package-private 供单测锁契约：字段序/GBK 语义/畸形行跳过）。 */
    static List<OverseasIndex> parseOverseas(String gbkBody) {
        List<OverseasIndex> out = new ArrayList<>();
        for (String stmt : gbkBody.split(";")) {
            int q1 = stmt.indexOf('"');
            int q2 = stmt.lastIndexOf('"');
            if (q1 < 0 || q2 <= q1) {
                continue;
            }
            String[] f = stmt.substring(q1 + 1, q2).split("~");
            if (f.length < 33) {
                continue;
            }
            Double price = parse(f[3]);
            Double prev = parse(f[4]);
            Double pct = parse(f[32]);
            if (price == null || f[1].isBlank()) {
                continue;
            }
            out.add(new OverseasIndex(f[2], f[1], price, prev, pct, f[30]));
        }
        return out.isEmpty() ? null : out;
    }
}
