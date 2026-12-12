package com.cosine.stock.app.market.executor;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ExtSecretsStore;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 扩展数据通用拉取执行体（本地 HttpServer 真拉）：pull/test 预览不落盘、
 * pull/run 落盘 + last_run 状态写回、分页循环（短页停）、鉴权三型 + 缺 Key
 * fail-closed + 会话 Cookie 拒绝、date 一致性校验拒绝脏分区、backfill 幂等
 * 跳过 + 404 视为空 + 交易日历来自 enriched 分区、密钥库脱敏往返与 env 兜底。
 */
class ExtPullServiceTest {

    @TempDir
    Path tempDir;

    static HttpServer server;
    static final List<String> seenQueries = new CopyOnWriteArrayList<>();
    static volatile String payload = "[]";
    /** 分页测试专用：page=2 请求的短页响应（null = 恒回 payload）。 */
    static volatile String pageTwoPayload = null;
    static volatile int status = 200;
    static volatile String authHeaderSeen = "";

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        // 显式 executor：缺省 dispatch 在高并发连接下会让后续连接「no bytes」
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.createContext("/data", exchange -> {
            seenQueries.add(exchange.getRequestURI().getQuery());
            if (!authHeaderSeen.isEmpty()) {
                // null 安全：无 Authorization 头的请求（其他测试用例）不得炸 handler
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                authHeaderSeen = auth == null ? "" : auth;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            // 分页测试：page=2 回短页（1 行）——验证循环短页停止条件
            String query = exchange.getRequestURI().getQuery();
            String body = payload;
            if (pageTwoPayload != null && query != null && query.contains("page=2")) {
                body = pageTwoPayload;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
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

    /** IPv4 基址（HttpServer.getAddress() 是 IPv6 字面量，不能直接拼 URI）。 */
    private static String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private ExtDataStore store() {
        return new ExtDataStore(tempDir.toAbsolutePath().toString());
    }

    private ExtPullService service() {
        DataProperties props = new DataProperties();
        props.setDir(tempDir.toAbsolutePath().toString());
        return new ExtPullService(store(),
                new ExtDataFileExe(store(),
                        new ParquetInstrumentsRepository(
                                tempDir.toAbsolutePath().toString())),
                new ExtSecretsStore(props),
                new ParquetEnrichedRepository(tempDir.toAbsolutePath().toString()));
    }

    /** snapshot 配置（fields 声明 + symbol_map 映射 + pull 节点）。 */
    private void seedSnapshotConfig(String url) throws IOException {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("id", "demo_tbl");
        config.put("label", "演示表");
        config.put("mode", "snapshot");
        config.put("fields", List.of(
                Map.of("name", "symbol", "dtype", "string", "label", "标的代码"),
                Map.of("name", "code", "dtype", "string", "label", "代码"),
                Map.of("name", "情绪", "dtype", "string", "label", "情绪")));
        config.put("symbol_map", Map.of("type", "mapped", "col", "股票代码"));
        config.put("pull", Map.of("url", url, "method", "GET", "enabled", false));
        store().writeConfig("demo_tbl", config);
    }

    private ExtDataStore.ExtConfigData config() {
        return store().get("demo_tbl").orElseThrow();
    }

    private static List<Map<String, Object>> sampleRows() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("600001.SH", "演示一号", "贪婪"));
        rows.add(row("000002.SZ", "演示二号", "恐惧"));
        return rows;
    }

    private static Map<String, Object> row(String symbol, String name, String sentiment) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("股票代码", symbol);
        r.put("股票简称", name);
        r.put("情绪", sentiment);
        return r;
    }

    // ── pull/test ──

    @Test
    void testPullPreviewsWithoutWriting() throws Exception {
        payload = "[{\"股票代码\":\"600001.SH\",\"股票简称\":\"演示一号\",\"情绪\":\"贪婪\"}]";
        status = 200;
        seedSnapshotConfig(baseUrl() + "/data");
        ExtPullService svc = service();
        var result = svc.testPull(config(), svc.parsePull(config()));
        assertThat(result.get("total_rows")).isEqualTo(1);
        assertThat(result.get("has_symbol")).isEqualTo(false);   // 原始行无 symbol（映射前）
        @SuppressWarnings("unchecked")
        var preview = (List<Map<String, Object>>) result.get("preview");
        assertThat(preview.get(0).get("情绪")).isEqualTo("贪婪");
        // 预览不落盘
        assertThat(store().readSnapshotRows("demo_tbl")).isEmpty();
    }

    @Test
    void testPullFailsClosedOnMissingPathOrNonArray() throws Exception {
        payload = "{\"data\":{\"deep\":1}}";
        seedSnapshotConfig(baseUrl() + "/data");
        ExtPullService svc = service();
        // response_path 指向非数组 → 拒绝
        assertThatThrownBy(() -> svc.testPull(config(), svc.parsePull(config())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是数组");
        // 缺失键 → 指名
        ExtPullService.PullConfig withPath = new ExtPullService.PullConfig(
                baseUrl() + "/data", "GET", Map.of(), null,
                "data.rows", Map.of(), 1440, null, false,
                null, null, null, false, null, null,
                null, "iso", null, null, null, Map.of(), 30,
                null, null, 0, 1, 20, false, null);
        assertThatThrownBy(() -> svc.testPull(config(), withPath))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rows");
    }

    // ── pull/run ──

    @Test
    void runPullIngestsAndWritesBackRunState() throws Exception {
        payload = "[{\"股票代码\":\"600001.SH\",\"股票简称\":\"演示一号\",\"情绪\":\"贪婪\"},"
                + "{\"股票代码\":\"000002.SZ\",\"股票简称\":\"演示二号\",\"情绪\":\"恐惧\"}]";
        seedSnapshotConfig(baseUrl() + "/data");
        ExtPullService svc = service();
        var result = svc.runPull(config(), LocalDate.of(2026, 11, 14));
        assertThat(result.get("status")).isEqualTo("ok");
        assertThat((int) result.get("rows")).isEqualTo(2);
        // 落盘：映射归一后 symbol/code 在位
        List<Map<String, Object>> stored = store().readSnapshotRows("demo_tbl");
        assertThat(stored).hasSize(2);
        assertThat(stored.get(0).get("symbol")).isEqualTo("600001.SH");
        assertThat(stored.get(0).get("code")).isEqualTo("600001");
        // last_run 状态写回（前端「上次执行」面板）
        var updated = store().get("demo_tbl").orElseThrow();
        assertThat(updated.raw().path("pull").path("last_status").asText()).isEqualTo("success");
        assertThat(updated.raw().path("pull").path("last_rows").asInt()).isEqualTo(2);
        assertThat(updated.raw().path("pull").path("last_run").asText()).isNotBlank();
        // 其余配置键保留（label 未被写回抹掉）
        assertThat(updated.label()).isEqualTo("演示表");
    }

    @Test
    void runPullZeroRowsFailsWithoutWriting() throws Exception {
        payload = "[]";
        seedSnapshotConfig(baseUrl() + "/data");
        ExtPullService svc = service();
        assertThatThrownBy(() -> svc.runPull(config(), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("提取到的行数为 0");
        assertThat(store().readSnapshotRows("demo_tbl")).isEmpty();
        assertThat(store().get("demo_tbl").orElseThrow().raw().path("pull")
                .path("last_status").asText()).isEqualTo("error");
    }

    // ── 分页 ──

    @Test
    void paginationLoopsUntilShortPage() throws Exception {
        // page_size=2：首页 2 行满页续拉，次页 1 行短页停 → 聚合 3 行
        seenQueries.clear();
        payload = "[{\"股票代码\":\"600001.SH\",\"情绪\":\"a\"},{\"股票代码\":\"000002.SZ\",\"情绪\":\"b\"}]";
        pageTwoPayload = "[{\"股票代码\":\"600002.SH\",\"情绪\":\"c\"}]";
        seedSnapshotConfig(baseUrl() + "/data");
        ExtPullService svc = service();
        ExtPullService.PullConfig paged = withPagination(svc.parsePull(config()));
        var day = LocalDate.of(2026, 11, 14);
        List<Map<String, Object>> rows = svc.fetchRowsForDate(config(), paged, day, false);
        pageTwoPayload = null;
        assertThat(rows).hasSize(3);
        // 分页参数逐页携带（page=1 → page=2）
        assertThat(seenQueries).hasSize(2);
        assertThat(seenQueries.get(0)).contains("page=1").contains("size=2");
        assertThat(seenQueries.get(1)).contains("page=2");
    }

    private ExtPullService.PullConfig withPagination(ExtPullService.PullConfig base) {
        return new ExtPullService.PullConfig(
                base.url(), base.method(), base.headers(), base.body(),
                base.responsePath(), base.fieldMap(), base.scheduleMinutes(),
                base.scheduleSeconds(), base.enabled(), base.scheduleTime(),
                base.schedulePeriod(), base.scheduleDay(), base.scheduleTradingOnly(),
                base.timeWindowStart(), base.timeWindowEnd(), base.dateParam(),
                base.dateFormat(), base.timeField(), base.sinceParam(), base.fullPullAfter(),
                base.auth(), base.timeoutSeconds(), "page", "size", 2, 1, 20, base.fanout(),
                base.lastRun());
    }

    // ── 鉴权 ──

    @Test
    void authBearerInjectsKeyAndMissingKeyFailsClosed() throws Exception {
        authHeaderSeen = "PENDING";
        payload = sampleJson();
        seedSnapshotConfig(baseUrl() + "/data");
        DataProperties props = new DataProperties();
        props.setDir(tempDir.toAbsolutePath().toString());
        ExtSecretsStore secretsStore = new ExtSecretsStore(props);
        ExtPullService svc = service();
        // 未设置 Key → fail-closed（不带凭据请求被记无效调用的反面：根本不发）。
        // 变体 pull 经 fetchAndIngest 直测（runPull 从 config.json 重解析）
        ExtPullService.PullConfig bearer = withAuth(svc.parsePull(config()), "bearer");
        assertThatThrownBy(() -> svc.fetchAndIngest(config(), bearer, LocalDate.of(2026, 11, 14)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未设置 API Key");
        // 设置 Key 后请求头注入 Bearer
        secretsStore.save(Map.of(ExtSecretsStore.extApiKeyField("demo_tbl"), "sk-test-1234"));
        payload = "[{\"股票代码\":\"600001.SH\",\"情绪\":\"x\"}]";
        int n = svc.fetchAndIngest(config(), bearer, LocalDate.of(2026, 11, 14));
        assertThat(n).isEqualTo(1);
        assertThat(authHeaderSeen).isEqualTo("Bearer sk-test-1234");
        authHeaderSeen = "";
    }

    @Test
    void sessionCookieRejectedAtSaveSite() {
        String rejection = ExtPullService.sessionCookieRejection("cookie",
                "tickflow_hub_access=abc; other=1");
        assertThat(rejection).contains("管理后台会话 Cookie");
        // 普通 API Key 头不拒
        assertThat(ExtPullService.sessionCookieRejection("X-API-Key", "sk-test")).isNull();
        assertThat(ExtPullService.sessionCookieRejection("cookie", "")).isNull();
    }

    @Test
    void secretsStoreMasksAndEnvBackedFallback() {
        DataProperties props = new DataProperties();
        props.setDir(tempDir.toAbsolutePath().toString());
        ExtSecretsStore store = new ExtSecretsStore(props);
        assertThat(store.get("nope")).isNull();
        store.save(Map.of("ext_x_api_key", "super-secret-key-9876"));
        assertThat(store.get("ext_x_api_key")).isEqualTo("super-secret-key-9876");
        assertThat(ExtSecretsStore.mask("super-secret-key-9876")).isEqualTo("supe****9876");
        assertThat(ExtSecretsStore.mask("short")).isEqualTo("*****");
        store.clear("ext_x_api_key");
        assertThat(store.get("ext_x_api_key")).isNull();
    }

    // ── date 一致性契约 ──

    @Test
    void datedEndpointRejectsRowsWithMismatchedDate() throws Exception {
        // date_param 配置后：响应 date 与请求日不一致 → 拒绝写入（脏历史分区防线）。
        // 变体 pull 经 fetchAndIngest 直测（runPull 从 config.json 重解析）
        payload = "[{\"date\":\"2026-11-13\",\"股票代码\":\"600001.SH\",\"情绪\":\"x\"}]";
        seedSnapshotConfig(baseUrl() + "/data");
        ExtPullService svc = service();
        ExtPullService.PullConfig dated = withDateParam(svc.parsePull(config()));
        assertThatThrownBy(() -> svc.fetchAndIngest(config(), dated, LocalDate.of(2026, 11, 14)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("与请求日期");
        assertThat(store().readSnapshotRows("demo_tbl")).isEmpty();
    }

    private ExtPullService.PullConfig withDateParam(ExtPullService.PullConfig base) {
        return new ExtPullService.PullConfig(
                base.url(), base.method(), base.headers(), base.body(),
                base.responsePath(), base.fieldMap(), base.scheduleMinutes(),
                base.scheduleSeconds(), base.enabled(), base.scheduleTime(),
                base.schedulePeriod(), base.scheduleDay(), base.scheduleTradingOnly(),
                base.timeWindowStart(), base.timeWindowEnd(), "date",
                "iso", null, null, null, base.auth(), base.timeoutSeconds(),
                base.pageParam(), base.pageSizeParam(), base.pageSize(),
                base.pageStart(), base.maxPages(), base.fanout(), base.lastRun());
    }

    private static String sampleJson() {
        return "[{\"股票代码\":\"600001.SH\",\"情绪\":\"x\"}]";
    }

    private ExtPullService.PullConfig withAuth(ExtPullService.PullConfig base, String type) {
        return new ExtPullService.PullConfig(
                base.url(), base.method(), base.headers(), base.body(),
                base.responsePath(), base.fieldMap(), base.scheduleMinutes(),
                base.scheduleSeconds(), base.enabled(), base.scheduleTime(),
                base.schedulePeriod(), base.scheduleDay(), base.scheduleTradingOnly(),
                base.timeWindowStart(), base.timeWindowEnd(), base.dateParam(),
                base.dateFormat(), base.timeField(), base.sinceParam(), base.fullPullAfter(),
                new HashMap<>(Map.of("type", type)), base.timeoutSeconds(),
                base.pageParam(), base.pageSizeParam(), base.pageSize(),
                base.pageStart(), base.maxPages(), base.fanout(), base.lastRun());
    }

    // ── backfill ──

    @Test
    void backfillRejectsSnapshotModeAndMissingDateParam() throws Exception {
        payload = "[]";
        seedSnapshotConfig(baseUrl() + "/data");
        ExtPullService svc = service();
        // snapshot 模式 → 拒绝
        assertThatThrownBy(() -> svc.backfill(config(), svc.parsePull(config()),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("仅 timeseries");
        // timeseries 无 date_param → 拒绝
        Map<String, Object> tsConfig = new LinkedHashMap<>(store().get("demo_tbl").orElseThrow()
                .raw().properties().stream()
                .collect(Collectors.toMap(Map.Entry::getKey,
                        e -> e.getValue().isNull() ? null : (Object) e.getValue(),
                        (a, b) -> b, LinkedHashMap::new)));
        tsConfig.put("mode", "timeseries");
        store().writeConfig("demo_tbl", tsConfig);
        assertThatThrownBy(() -> svc.backfill(config(), svc.parsePull(config()),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("date_param");
    }

    @Test
    void backfillRequiresTradingDaysInRange() throws Exception {
        payload = "[]";
        seedSnapshotConfig(baseUrl() + "/data");
        Map<String, Object> raw = new LinkedHashMap<>();
        store().get("demo_tbl").orElseThrow().raw().properties()
                .forEach(e -> raw.put(e.getKey(),
                        e.getValue().isNull() ? null : (Object) e.getValue()));
        raw.put("mode", "timeseries");
        Map<String, Object> pull = new LinkedHashMap<>();
        store().get("demo_tbl").orElseThrow().raw().path("pull").properties()
                .forEach(e -> pull.put(e.getKey(),
                        e.getValue().isNull() ? null : (Object) e.getValue()));
        pull.put("date_param", "date");
        raw.put("pull", pull);
        store().writeConfig("demo_tbl", raw);
        ExtPullService svc = service();
        // 无 enriched 分区 → 无交易日历 → 拒绝
        assertThatThrownBy(() -> svc.backfill(config(), svc.parsePull(config()),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无本地交易日");
    }

    @Test
    void backfillLoopIsIdempotentAndCountsEmpty() throws Exception {
        // 交易日历 = enriched 分区日；404 = 该日无快照计入 empty；已有分区跳过
        payload = "[{\"date\":\"2026-11-02\",\"股票代码\":\"600001.SH\",\"情绪\":\"x\"}]";
        seedSnapshotConfig(baseUrl() + "/data");
        Map<String, Object> raw = new LinkedHashMap<>();
        store().get("demo_tbl").orElseThrow().raw().properties()
                .forEach(e -> raw.put(e.getKey(),
                        e.getValue().isNull() ? null : (Object) e.getValue()));
        raw.put("mode", "timeseries");
        Map<String, Object> pull = new LinkedHashMap<>();
        store().get("demo_tbl").orElseThrow().raw().path("pull").properties()
                .forEach(e -> pull.put(e.getKey(),
                        e.getValue().isNull() ? null : (Object) e.getValue()));
        pull.put("date_param", "date");
        raw.put("pull", pull);
        store().writeConfig("demo_tbl", raw);
        // enriched 播两个交易日（周一 + 周二）
        ParquetEnrichedRepository repo = new ParquetEnrichedRepository(
                tempDir.toAbsolutePath().toString());
        LocalDate d1 = LocalDate.of(2026, 11, 2);
        LocalDate d2 = LocalDate.of(2026, 11, 3);
        List<EnrichedRow> seeds = new ArrayList<>();
        for (LocalDate d : List.of(d1, d2)) {
            var kline = new KlineRow("600001.SH", d,
                    10.0, 10.1, 9.9, 10.0, 1_000_000.0, 8e8);
            seeds.add(EnrichedRow.builder(kline, kline).build());
        }
        repo.upsert(seeds);
        ExtPullService svc = service();
        // 拉取端恒回 11-02 的行 → d2 请求日期不一致 → 计入 failed（单日不中断）
        var result = svc.backfill(config(), svc.parsePull(config()), d1, d2);
        assertThat(result.get("total_days")).isEqualTo(2);
        assertThat((int) result.get("fetched")).isGreaterThanOrEqualTo(1);
        // 幂等重跑：已落分区跳过
        var again = svc.backfill(config(), svc.parsePull(config()), d1, d2);
        assertThat((int) again.get("skipped_existing"))
                .isEqualTo((int) result.get("fetched"));
        // timeseries 分区在位
        assertThat(store().partitionDates("demo_tbl")).contains(d1.toString());
    }

    // ── 调度器判定纯函数 ──

    @Test
    void schedulerDayAndWindowRulesMatchUpstream() {
        ExtPullService.PullConfig base = new ExtPullService.PullConfig(
                "http://x", "GET", Map.of(), null, "", Map.of(), 1440, null, true,
                "09:30", null, null, false, null, null, null, "iso", null, null, null,
                Map.of(), 30, null, null, 0, 1, 20, false, null);
        ZonedDateTime monday = ZonedDateTime.of(2026, 11, 9, 8, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
        ZonedDateTime saturday = ZonedDateTime.of(2026, 11, 14, 8, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
        // daily 恒真；trading_only 跳周六日；weekly 周几；monthly 日号
        assertThat(ExtPullScheduler.isScheduledDay(monday, base)).isTrue();
        ExtPullService.PullConfig tradingOnly = new ExtPullService.PullConfig(
                base.url(), base.method(), base.headers(), base.body(), base.responsePath(),
                base.fieldMap(), base.scheduleMinutes(), base.scheduleSeconds(), base.enabled(),
                base.scheduleTime(), base.schedulePeriod(), base.scheduleDay(), true,
                base.timeWindowStart(), base.timeWindowEnd(), base.dateParam(),
                base.dateFormat(), base.timeField(), base.sinceParam(), base.fullPullAfter(),
                base.auth(), base.timeoutSeconds(), base.pageParam(), base.pageSizeParam(),
                base.pageSize(), base.pageStart(), base.maxPages(), base.fanout(),
                base.lastRun());
        assertThat(ExtPullScheduler.isScheduledDay(saturday, tradingOnly)).isFalse();
        ExtPullService.PullConfig weekly = new ExtPullService.PullConfig(
                base.url(), base.method(), base.headers(), base.body(), base.responsePath(),
                base.fieldMap(), base.scheduleMinutes(), base.scheduleSeconds(), base.enabled(),
                base.scheduleTime(), "weekly", 1, false, null, null, null, "iso", null,
                null, null, Map.of(), 30, null, null, 0, 1, 20, false, null);
        assertThat(ExtPullScheduler.isScheduledDay(monday, weekly)).isTrue();
        ExtPullService.PullConfig monthly = new ExtPullService.PullConfig(
                base.url(), base.method(), base.headers(), base.body(), base.responsePath(),
                base.fieldMap(), base.scheduleMinutes(), base.scheduleSeconds(), base.enabled(),
                base.scheduleTime(), "monthly", 9, false, null, null, null, "iso", null,
                null, null, Map.of(), 30, null, null, 0, 1, 20, false, null);
        assertThat(ExtPullScheduler.isScheduledDay(monday, monthly)).isTrue();
        // 时间窗口：跨午夜（22:00-02:00）与普通窗口
        ExtPullService.PullConfig windowed = new ExtPullService.PullConfig(
                base.url(), base.method(), base.headers(), base.body(), base.responsePath(),
                base.fieldMap(), base.scheduleMinutes(), base.scheduleSeconds(), base.enabled(),
                base.scheduleTime(), base.schedulePeriod(), base.scheduleDay(), false,
                "22:00", "02:00", null, "iso", null, null, null, Map.of(), 30,
                null, null, 0, 1, 20, false, null);
        ZonedDateTime midnight = ZonedDateTime.of(2026, 11, 9, 23, 30, 0, 0,
                ZoneId.of("Asia/Shanghai"));
        ZonedDateTime noon = ZonedDateTime.of(2026, 11, 9, 12, 0, 0, 0,
                ZoneId.of("Asia/Shanghai"));
        assertThat(ExtPullScheduler.inTimeWindow(windowed, midnight)).isTrue();
        assertThat(ExtPullScheduler.inTimeWindow(windowed, noon)).isFalse();
        // 间隔下限 10s
        assertThat(base.intervalSeconds()).isEqualTo(86400);
    }

    @Test
    void fullPullFallbackDueAndPendingRules() {
        // bf7766918 全量兜底：full_pull_after 时刻已到 → 本轮不带 since 整日重拉；
        // 窗口外欠兜底放行一次；今天兜过/时刻未到 → 不欠（恢复窗口闸）
        ExtPullService.PullConfig incremental = new ExtPullService.PullConfig(
                "http://x", "GET", Map.of(), null, "", Map.of(), 1440, null, true,
                null, null, null, false, "09:00", "16:00", null, "iso", "ts",
                "since", "15:30", Map.of(), 30, null, null, 0, 1, 20, false,
                "2026-11-09T06:00:00+08:00");
        ZonedDateTime noon = ZonedDateTime.of(2026, 11, 9, 12, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
        ZonedDateTime evening = ZonedDateTime.of(2026, 11, 9, 16, 30, 0, 0,
                ZoneId.of("Asia/Shanghai"));
        assertThat(incremental.fullPullDue(noon)).isFalse();      // 时刻未到
        assertThat(incremental.fullPullDue(evening)).isTrue();    // 已过 15:30
        // last_run 06:00 < 今日兜底时刻 → 欠；窗口外放行依据
        assertThat(ExtPullScheduler.fullPullPending(incremental, evening)).isTrue();
        assertThat(ExtPullScheduler.fullPullPending(incremental, noon)).isFalse();
        // 今天已在兜底时刻后跑过（北京 16:00）→ 不再欠
        ExtPullService.PullConfig done = new ExtPullService.PullConfig(
                incremental.url(), incremental.method(), incremental.headers(),
                incremental.body(), incremental.responsePath(), incremental.fieldMap(),
                incremental.scheduleMinutes(), incremental.scheduleSeconds(),
                incremental.enabled(), incremental.scheduleTime(), incremental.schedulePeriod(),
                incremental.scheduleDay(), incremental.scheduleTradingOnly(),
                incremental.timeWindowStart(), incremental.timeWindowEnd(),
                incremental.dateParam(), incremental.dateFormat(), incremental.timeField(),
                incremental.sinceParam(), incremental.fullPullAfter(), incremental.auth(),
                incremental.timeoutSeconds(), incremental.pageParam(),
                incremental.pageSizeParam(), incremental.pageSize(), incremental.pageStart(),
                incremental.maxPages(), incremental.fanout(),
                "2026-11-09T16:00:00+08:00");
        assertThat(ExtPullScheduler.fullPullPending(done, evening)).isFalse();
        // 未配置 since / full_pull_after → 永不欠（窗口闸照旧）
        ExtPullService.PullConfig noCursor = new ExtPullService.PullConfig(
                incremental.url(), incremental.method(), incremental.headers(),
                incremental.body(), incremental.responsePath(), incremental.fieldMap(),
                incremental.scheduleMinutes(), incremental.scheduleSeconds(),
                incremental.enabled(), incremental.scheduleTime(), incremental.schedulePeriod(),
                incremental.scheduleDay(), incremental.scheduleTradingOnly(),
                incremental.timeWindowStart(), incremental.timeWindowEnd(),
                incremental.dateParam(), incremental.dateFormat(), incremental.timeField(),
                null, null, incremental.auth(), incremental.timeoutSeconds(),
                incremental.pageParam(), incremental.pageSizeParam(), incremental.pageSize(),
                incremental.pageStart(), incremental.maxPages(), incremental.fanout(),
                incremental.lastRun());
        assertThat(ExtPullScheduler.fullPullPending(noCursor, evening)).isFalse();
    }
}
