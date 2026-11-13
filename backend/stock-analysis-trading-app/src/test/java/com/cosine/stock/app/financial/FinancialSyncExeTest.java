package com.cosine.stock.app.financial;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.financial.FinancialTableStore;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 财务同步执行体（FIN-501，本地 HttpServer 真拉）：报表字段映射 + 上海零点 ms
 * → ISO 日期 + 数值透传、历史累积同步（存量只拉最新期/新标的补 8 期 + 合并）、
 * merge 覆盖/填空语义（公告日新者胜、无公告日不得压过带公告日行）、metrics
 * 指标链（income 反查期 → indicators 映射 + bps 快照推导）、shares 诚实空转、
 * trigger 无 key fail-closed、后台触发真写盘。
 */
class FinancialSyncExeTest {

    @TempDir
    Path tempDir;

    static HttpServer server;
    static final List<String> seenQueries = new CopyOnWriteArrayList<>();
    /** path → 响应体（信封已包好；未命中路径回调用方错误信封）。 */
    static final Map<String, String> payloads = new LinkedHashMap<>();
    /** path → item 行列表（信封由桩拼装，按 query 的 limit 截断——服务端分页语义）。 */
    static final Map<String, List<String>> itemPayloads = new LinkedHashMap<>();

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
        server.createContext("/", exchange -> {
            seenQueries.add(exchange.getRequestURI().getPath() + "?" + exchange.getRequestURI().getQuery());
            String path = exchange.getRequestURI().getPath();
            String body;
            List<String> items = itemPayloads.get(path);
            if (items != null) {
                int limit = Integer.MAX_VALUE;
                String query = exchange.getRequestURI().getQuery();
                if (query != null) {
                    for (String kv : query.split("&")) {
                        if (kv.startsWith("limit=")) {
                            limit = Integer.parseInt(kv.substring(6));
                        }
                    }
                }
                int n = Math.min(limit, items.size());
                body = "{\"code\":0,\"data\":{\"item\":[" + String.join(",", items.subList(0, n)) + "]}}";
            } else if (payloads.containsKey(path)) {
                body = payloads.get(path);
            } else {
                // 未注册路径 → 调用方错误信封（快失败，不进重试层）
                body = "{\"code\":1001,\"message\":\"not found\"}";
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @BeforeEach
    void reset() {
        seenQueries.clear();
        payloads.clear();
        itemPayloads.clear();
    }

    /** IPv4 基址（HttpServer.getAddress() 是 IPv6 字面量，不能直接拼 URI）。 */
    private static String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private FinancialTableStore store() {
        DataProperties props = new DataProperties();
        props.setDir(tempDir.toAbsolutePath().toString());
        return new FinancialTableStore(props);
    }

    private FinancialSyncExe exe(FuyaoKeyResolver keys) {
        FuyaoClient client = new FuyaoClient(
                WebClient.builder().baseUrl(baseUrl()).build(),
                duration -> { /* 测试不真睡 */ });
        ParquetInstrumentsRepository instruments =
                new ParquetInstrumentsRepository(tempDir.toAbsolutePath().toString());
        instruments.upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "600519.SH", "贵州茅台", "600519", "SSE", "stock"),
                new ParquetInstrumentsRepository.InstrumentRow(
                        "000858.SZ", "五粮液", "000858", "SZSE", "stock")));
        return new FinancialSyncExe(client, store(), instruments, keys, duration -> { });
    }

    // ── 报表拉取：字段映射 / 日期换算 / 数值透传 ──────────────────────────

    @Test
    void statementFetchMapsFieldsDatesAndPassthrough() {
        itemPayloads.put("/api/a-share/financials/income-statements", List.of("""
                  {"period_end_ms":1735574400000,"report_date_ms":1736784000000,
                   "operating_income":150.5,"net_profit":80.25,"basic_eps":6.35,
                   "extra_numeric":7,"extra_text":"skip-me","operating_income_missing":null}
                """));
        List<String> symbols = List.of("600519.SH");
        List<Map<String, Object>> rows = exe(FuyaoKeyResolver.fixed("k", "user"))
                .fetchStatements("income", symbols, 8, "k");
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        // canonical 映射 + 上海零点 ms → ISO 日期（+8h 按 UTC 解析）
        assertThat(row.get("symbol")).isEqualTo("600519.SH");
        assertThat(row.get("period_end")).isEqualTo("2024-12-31");
        assertThat(row.get("announce_date")).isEqualTo("2025-01-14");
        assertThat(row.get("revenue")).isEqualTo(150.5);
        assertThat(row.get("net_income")).isEqualTo(80.25);
        assertThat(row.get("basic_eps")).isEqualTo(6.35);
        // 扶摇独有数值字段原名透传；文本/缺失字段不透传
        assertThat(row.get("extra_numeric")).isEqualTo(7.0);
        assertThat(row).doesNotContainKey("extra_text");
        assertThat(row).doesNotContainKey("operating_income_missing");
        // 原生字段名不残留（已映射到 canonical）
        assertThat(row).doesNotContainKey("operating_income");
        // 单标的节流请求可见
        assertThat(seenQueries).anySatisfy(q -> {
            assertThat(q).contains("thscode=600519.SH").contains("period=quarterly").contains("limit=8");
        });
    }

    // ── 历史累积同步 ─────────────────────────────────────────────────────

    @Test
    void statementHistoryAccumulatesMissingSymbolsAndMerges() {
        // 存量表：600519.SH 旧期（2024-09-30，revenue=100）
        FinancialTableStore store = store();
        Map<String, Object> old = new LinkedHashMap<>();
        old.put("symbol", "600519.SH");
        old.put("period_end", "2024-09-30");
        old.put("announce_date", "2024-10-25");
        old.put("revenue", 100.0);
        store.writeTable("income", List.of(old));

        // A 只拉最新期（limit=1，新期 revenue=200）；B 新标的补 8 期历史
        // 上游按 period_end_ms 降序（最新在前）→ 列表最新排首，limit=1 截断取最新
        List<java.time.LocalDate> quarters = List.of(
                java.time.LocalDate.of(2024, 12, 31), java.time.LocalDate.of(2024, 9, 30),
                java.time.LocalDate.of(2024, 6, 30), java.time.LocalDate.of(2024, 3, 31),
                java.time.LocalDate.of(2023, 12, 31), java.time.LocalDate.of(2023, 9, 30),
                java.time.LocalDate.of(2023, 6, 30), java.time.LocalDate.of(2023, 3, 31));
        List<String> items = new ArrayList<>();
        for (java.time.LocalDate d : quarters) {
            // wire ms = epochDay×86400000 − 28800000，即上海零点口径
            long ms = d.toEpochDay() * 86_400_000L - 28_800_000L;
            items.add("{\"period_end_ms\":" + ms + ",\"report_date_ms\":" + ms
                    + ",\"operating_income\":200.0}");
        }
        itemPayloads.put("/api/a-share/financials/income-statements", items);
        FinancialSyncExe exe = exe(FuyaoKeyResolver.fixed("k", "user"));
        int written = exe.syncStatementHistory("income",
                List.of("600519.SH", "000858.SZ"), "k");
        assertThat(written).isEqualTo(10); // A 旧 1 + 新 1 = 2 行；B 8 行
        List<Map<String, Object>> rows = store.readTable("income");
        List<String> periods = rows.stream()
                .map(r -> String.valueOf(r.get("period_end"))).toList();
        assertThat(periods).contains("2024-09-30", "2024-12-31");
        long symbolARows = rows.stream()
                .filter(r -> "600519.SH".equals(r.get("symbol"))).count();
        assertThat(symbolARows).isEqualTo(2);
        long symbolBRows = rows.stream()
                .filter(r -> "000858.SZ".equals(r.get("symbol"))).count();
        assertThat(symbolBRows).isEqualTo(8);
        // A 新期覆盖值：2024-12-31 行 revenue=200
        Map<String, Object> newest = rows.stream()
                .filter(r -> "2024-12-31".equals(String.valueOf(r.get("period_end"))))
                .findFirst().orElseThrow();
        assertThat(newest.get("revenue")).isEqualTo(200.0);
        // 旧期值保留：600519.SH 2024-09-30 行 revenue=100（历史各期不被冲掉——未来函数防线）
        Map<String, Object> history = rows.stream()
                .filter(r -> "600519.SH".equals(r.get("symbol")))
                .filter(r -> "2024-09-30".equals(String.valueOf(r.get("period_end"))))
                .findFirst().orElseThrow();
        assertThat(history.get("revenue")).isEqualTo(100.0);
        // 请求面：存量标的 limit=1、新标的 limit=8
        assertThat(seenQueries.stream().filter(q -> q.contains("thscode=600519.SH")))
                .allSatisfy(q -> assertThat(q).contains("limit=1"));
        assertThat(seenQueries.stream().filter(q -> q.contains("thscode=000858.SZ")))
                .allSatisfy(q -> assertThat(q).contains("limit=8"));
    }

    @Test
    void emptyTableGoesFullHistory() {
        itemPayloads.put("/api/a-share/financials/balance-sheets", List.of(
                "{\"period_end_ms\":1735574400000,\"report_date_ms\":1736784000000,\"assets_total\":3e11}"));
        FinancialSyncExe exe = exe(FuyaoKeyResolver.fixed("k", "user"));
        exe.syncStatementHistory("balance_sheet", List.of("600519.SH"), "k");
        // 表为空 → 全量历史路径（limit=8，非 1）
        assertThat(seenQueries).anySatisfy(q -> assertThat(q).contains("limit=8"));
        assertThat(store().readTable("balance_sheet")).hasSize(1);
    }

    // ── merge 覆盖/填空语义（上游 _merge_report_history 直移断言）────────

    @Test
    void mergePrefersNewestAnnouncePerColumnAndFillsBlanks() {
        Map<String, Object> old = new LinkedHashMap<>();
        old.put("symbol", "600519.SH");
        old.put("period_end", "2024-09-30");
        old.put("announce_date", "2024-10-25");
        old.put("revenue", 100.0);
        old.put("total_profit", 10.0);
        Map<String, Object> newer = new LinkedHashMap<>();
        newer.put("symbol", "600519.SH");
        newer.put("period_end", "2024-09-30");
        newer.put("announce_date", "2025-01-13");
        newer.put("revenue", 200.0);
        newer.put("total_profit", null); // 新行缺列 → 旧行补齐（填空）

        List<Map<String, Object>> merged =
                FinancialTableStore.mergeReportHistory(List.of(old), List.of(newer));
        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).get("revenue")).isEqualTo(200.0);
        assertThat(merged.get(0).get("total_profit")).isEqualTo(10.0);

        // 无公告日行：不得压过带公告日的值
        Map<String, Object> noAnnounce = new LinkedHashMap<>();
        noAnnounce.put("symbol", "600519.SH");
        noAnnounce.put("period_end", "2024-09-30");
        noAnnounce.put("revenue", 999.0);
        List<Map<String, Object>> merged2 =
                FinancialTableStore.mergeReportHistory(List.of(old), List.of(newer), List.of(noAnnounce));
        assertThat(merged2.get(0).get("revenue")).isEqualTo(200.0);

        // 两条都无公告日：后写优先（keep="last" 同旧行为）
        Map<String, Object> noA1 = new LinkedHashMap<>(noAnnounce);
        noA1.put("revenue", 1.0);
        List<Map<String, Object>> merged3 =
                FinancialTableStore.mergeReportHistory(List.of(noA1), List.of(noAnnounce));
        assertThat(merged3.get(0).get("revenue")).isEqualTo(999.0);
    }

    @Test
    void mergeDropsRowsWithoutHistoryKeys() {
        Map<String, Object> broken = new LinkedHashMap<>();
        broken.put("symbol", "600519.SH");
        broken.put("revenue", 1.0); // 无 period_end
        assertThat(FinancialTableStore.mergeReportHistory(List.of(broken))).isEmpty();
        assertThat(FinancialTableStore.mergeReportHistory()).isEmpty();
        assertThat(FinancialTableStore.mergeReportHistory((List<Map<String, Object>>) null)).isEmpty();
    }

    // ── metrics 指标链 ───────────────────────────────────────────────────

    @Test
    void metricsChainDerivesBpsAndMapsIndicators() {
        // 利润表 limit=1 反查最新披露期
        itemPayloads.put("/api/a-share/financials/income-statements", List.of("""
                  {"period_end_ms":1727625600000,"report_date_ms":1730304000000,
                   "fiscal_year":2024,"fiscal_period":"Q3","basic_eps":2.5}
                """));
        // 指标：官方 index_id 映射 + 未知 id 原名透传 + 数值字符串解析
        payloads.put("/api/a-share/financials/indicators", """
                {"code":0,"data":{"thscode":"600519.SH","report":"2024-3","abilities":[
                  {"ability":"profitability","indicators":[
                    {"index_id":"index_weighted_avg_roe","value":"0.15"},
                    {"index_id":"mystery_index","value":"7"}]},
                  {"ability":"growth","indicators":[
                    {"index_id":"calculate_operating_income_yoy_growth_ratio","value":"0.12"},
                    {"index_id":"null_metric","value":null}]}
                ]}}
                """);
        // bps：估值 pb_mrq=5、行情 last_price=50 → 10
        payloads.put("/api/a-share/valuations/snapshot", """
                {"code":0,"data":{"item":[
                  {"thscode":"600519.SH","pb_mrq":5.0}
                ]}}
                """);
        payloads.put("/api/a-share/prices/snapshot", """
                {"code":0,"data":{"item":[
                  {"thscode":"600519.SH","last_price":50.0}
                ]}}
                """);
        FinancialSyncExe exe = exe(FuyaoKeyResolver.fixed("k", "user"));
        int written = exe.syncTable("metrics", "k", List.of("600519.SH"));
        assertThat(written).isEqualTo(1);
        List<Map<String, Object>> rows = store().readTable("metrics");
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("symbol")).isEqualTo("600519.SH");
        assertThat(row.get("period_end")).isEqualTo("2024-09-30");
        assertThat(row.get("eps_basic")).isEqualTo(2.5);
        assertThat(row.get("bps")).isEqualTo(10.0);
        assertThat(row.get("roe")).isEqualTo(0.15);
        assertThat(row.get("revenue_yoy")).isEqualTo(0.12);
        assertThat(row.get("mystery_index")).isEqualTo(7.0);
        assertThat(row).doesNotContainKey("null_metric");
        // 指标请求带 report=2024-3（fiscal_year-fiscal_period 反解）
        assertThat(seenQueries).anySatisfy(q ->
                assertThat(q).contains("report=2024-3"));
    }

    @Test
    void metricsAccumulatesExistingHistory() {
        itemPayloads.put("/api/a-share/financials/income-statements", List.of("""
                  {"period_end_ms":1727625600000,"report_date_ms":1730304000000,
                   "fiscal_year":2024,"fiscal_period":"Q3"}
                """));
        payloads.put("/api/a-share/financials/indicators",
                "{\"code\":0,\"data\":{\"abilities\":[]}}");
        FinancialTableStore store = store();
        Map<String, Object> oldPeriod = new LinkedHashMap<>();
        oldPeriod.put("symbol", "600519.SH");
        oldPeriod.put("period_end", "2024-06-30");
        oldPeriod.put("roe", 0.2);
        store.writeTable("metrics", List.of(oldPeriod));
        exe(FuyaoKeyResolver.fixed("k", "user")).syncTable("metrics", "k", List.of("600519.SH"));
        List<String> periods = store.readTable("metrics").stream()
                .map(r -> String.valueOf(r.get("period_end"))).toList();
        assertThat(periods).contains("2024-06-30", "2024-09-30");
    }

    // ── shares 诚实空转 / trigger 门面 ────────────────────────────────────

    @Test
    void sharesSyncIsHonestNoop() {
        int written = exe(FuyaoKeyResolver.fixed("k", "user"))
                .syncTable("shares", "k", List.of("600519.SH"));
        assertThat(written).isZero();
        assertThat(seenQueries).isEmpty(); // 无任何远端请求
        assertThat(tempDir.resolve("financials").resolve("shares").resolve("part.parquet"))
                .doesNotExist();
    }

    @Test
    void unknownTableIsNoop() {
        assertThat(exe(FuyaoKeyResolver.fixed("k", "user"))
                .syncTable("bogus", "k", List.of("600519.SH"))).isZero();
    }

    @Test
    void triggerFailsClosedWithoutKey() {
        FinancialSyncExe exe = exe(FuyaoKeyResolver.fixed(null, null));
        FinancialSyncExe.TriggerResult result = exe.trigger("income");
        assertThat(result.started()).isFalse();
        assertThat(result.reason()).contains("API Key");
        assertThat(exe.isSyncing()).isFalse();
    }

    @Test
    void triggerFailsClosedWithoutSymbols() throws IOException {
        // 空宇宙：instruments 目录不存在
        ParquetInstrumentsRepository empty =
                new ParquetInstrumentsRepository(tempDir.resolve("no-such").toString());
        FuyaoClient client = new FuyaoClient(
                WebClient.builder().baseUrl(baseUrl()).build(), duration -> { });
        FinancialSyncExe exe = new FinancialSyncExe(client, store(), empty,
                FuyaoKeyResolver.fixed("k", "user"), duration -> { });
        FinancialSyncExe.TriggerResult result = exe.trigger(null);
        assertThat(result.started()).isFalse();
        assertThat(result.reason()).contains("标的清单");
    }

    @Test
    void triggerRunsBackgroundAndWrites() throws Exception {
        itemPayloads.put("/api/a-share/financials/income-statements", List.of(
                "{\"period_end_ms\":1735574400000,\"report_date_ms\":1736784000000,\"operating_income\":150.5}"));
        FinancialSyncExe exe = exe(FuyaoKeyResolver.fixed("k", "user"));
        FinancialSyncExe.TriggerResult result = exe.trigger("income");
        assertThat(result.started()).isTrue();
        Path part = tempDir.resolve("financials").resolve("income").resolve("part.parquet");
        // 后台虚拟线程异步落盘：轮询等待（≤5s）
        for (int i = 0; i < 50 && Files.notExists(part); i++) {
            Thread.sleep(100);
        }
        assertThat(part).exists();
        assertThat(exe.isSyncing()).isFalse();
        assertThat(store().readTable("income")).hasSize(2);
    }

    // ── 静态助手 ─────────────────────────────────────────────────────────

    @Test
    void isoOfMsConvertsShanghaiMidnight() {
        // 2024-12-31 上海零点（UTC 前日 16:00）
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(FinancialSyncExe.isoOfMs(mapper.valueToTree(1735574400000L)))
                .isEqualTo("2024-12-31");
        assertThat(FinancialSyncExe.isoOfMs(mapper.nullNode())).isNull();
        assertThat(FinancialSyncExe.isoOfMs(mapper.valueToTree("not-a-number"))).isNull();
    }

    @Test
    void reportQuarterParsesFyAndQ() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(FinancialSyncExe.reportQuarter(mapper.valueToTree("FY"))).isEqualTo(4);
        assertThat(FinancialSyncExe.reportQuarter(mapper.valueToTree("Q1"))).isEqualTo(1);
        assertThat(FinancialSyncExe.reportQuarter(mapper.valueToTree("3"))).isEqualTo(3);
        assertThat(FinancialSyncExe.reportQuarter(mapper.nullNode())).isZero();
        assertThat(FinancialSyncExe.reportQuarter(mapper.valueToTree("bogus"))).isZero();
    }

    @Test
    void toFloatNeverFabricates() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(FinancialSyncExe.toFloat(mapper.valueToTree("0.15"))).isEqualTo(0.15);
        assertThat(FinancialSyncExe.toFloat(mapper.valueToTree(3))).isEqualTo(3.0);
        assertThat(FinancialSyncExe.toFloat(mapper.nullNode())).isNull();
        assertThat(FinancialSyncExe.toFloat(mapper.valueToTree("nan-ish"))).isNull();
        assertThat(FinancialSyncExe.toFloat(null)).isNull();
    }
}
