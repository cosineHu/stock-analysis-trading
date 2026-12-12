package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ExtSecretsStore;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 扩展数据通用拉取执行体（上游 app/services/ext_pull.py 直移）：请求外部 API
 * → response_path 提取 → field_map 映射 → 分页循环（GET）/鉴权注入（none/
 * bearer/header/query，Key 在 {@link ExtSecretsStore}）→ 行校验（symbol/code
 * 在位、date_param 响应日期一致性）→ 经 {@link ExtDataFileExe} 落盘链写入。
 *
 * <p>金融契约（上游同款 fail-closed）：
 * <ul>
 *   <li>date_param 已配置时响应行的 date 字段（若提供）必须与请求日期一致——
 *       服务端忽略日期参数会把当日值写进历史分区，时序口径错乱；</li>
 *   <li>鉴权配置了但 Key 未设置 → 直接报错（不带凭据请求被服务端记无效调用）；</li>
 *   <li>会话 Cookie（tickflow_hub_access）不能当服务间长期凭据，三处拒绝
 *       （保存配置/保存 Key/发请求）；</li>
 *   <li>0 行 = 失败不写（空响应与拉取失败同判——静默空分区会让前端误以为
 *       数据已同步）。</li>
 * </ul>
 *
 * <p>诚实边界（checkpoint §十四）：两级拉取 fanout 不移植（目录→明细配方是
 * 上游特定数据服务的形态，配置了 fanout 的 pull 拒绝并指明）；策略缓存失效
 * 不做（本仓无 strategy_cache 依赖 ext 表）。
 */
@Component
public class ExtPullService {

    private static final Logger log = LoggerFactory.getLogger(ExtPullService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId CN_TZ = ZoneId.of("Asia/Shanghai");
    /** 单次回补上限（上游 MAX_BACKFILL_DAYS，同步端点控制请求时长）。 */
    public static final int MAX_BACKFILL_DAYS = 120;
    /** 相邻回补请求间隔 ms（对数据源限速；上游 0.3s）。 */
    static final long BACKFILL_DAY_INTERVAL_MS = 300;
    /** 429 退避时长 ms + 连续中止阈值（上游同值）。 */
    static final long BACKFILL_429_WAIT_MS = 30_000;
    static final int BACKFILL_MAX_CONSECUTIVE_429 = 3;
    /** 分页 max_pages 缺省（上游 PullConfigReq 同值）。 */
    static final int DEFAULT_MAX_PAGES = 20;
    static final int DEFAULT_PAGE_SIZE = 0;
    static final int DEFAULT_PAGE_START = 1;
    static final int DEFAULT_TIMEOUT_SECONDS = 30;

    /** Hub 管理后台会话 Cookie 名——24h 有效期浏览器会话，不能当长期凭据。 */
    private static final Set<String> HUB_SESSION_COOKIES = Set.of("tickflow_hub_access");

    private final ExtDataStore store;
    private final ExtDataFileExe fileExe;
    private final ExtSecretsStore secrets;
    private final ParquetEnrichedRepository enrichedRepository;

    public ExtPullService(ExtDataStore store, ExtDataFileExe fileExe,
                          ExtSecretsStore secrets, ParquetEnrichedRepository enrichedRepository) {
        this.store = store;
        this.fileExe = fileExe;
        this.secrets = secrets;
        this.enrichedRepository = enrichedRepository;
    }

    // ── PullConfig（config.json pull 节点的类型化视图，缺省对齐上游） ──

    public record PullConfig(
            String url, String method, Map<String, String> headers, String body,
            String responsePath, Map<String, String> fieldMap,
            int scheduleMinutes, Integer scheduleSeconds, boolean enabled,
            String scheduleTime, String schedulePeriod, Integer scheduleDay,
            boolean scheduleTradingOnly, String timeWindowStart, String timeWindowEnd,
            String dateParam, String dateFormat, String timeField, String sinceParam,
            String fullPullAfter,
            Map<String, String> auth, int timeoutSeconds,
            String pageParam, String pageSizeParam, int pageSize, int pageStart,
            int maxPages, boolean fanout, String lastRun) {

        /** 分页是否激活（仅 GET；上游同语义）。 */
        public boolean paged() {
            return pageParam != null && "GET".equalsIgnoreCase(method);
        }

        /** 间隔制有效间隔秒（schedule_seconds 优先，下限 10）。 */
        public long intervalSeconds() {
            long raw = scheduleSeconds != null ? scheduleSeconds : scheduleMinutes * 60L;
            return Math.max(raw, 10);
        }

        /**
         * 全量兜底时刻已到（上游 bf7766918 {@code since_cursor} 同式）：北京墙钟
         * ≥ full_pull_after（HH:MM）→ 本轮不带 since 整日重拉一次，修复增量游标
         * 漂移（源改历史/漏行）；兜底前维持增量。缺省/非法 = 永不兜底。
         */
        public boolean fullPullDue(ZonedDateTime now) {
            if (fullPullAfter == null || fullPullAfter.isBlank()) {
                return false;
            }
            String clock = now.withZoneSameInstant(CN_TZ)
                    .format(DateTimeFormatter.ofPattern("HH:mm"));
            return clock.compareTo(fullPullAfter.trim()) >= 0;
        }
    }

    public PullConfig parsePull(ExtDataStore.ExtConfigData config) {
        JsonNode p = config.raw().path("pull");
        return new PullConfig(
                p.path("url").asText(""),
                p.path("method").asText("GET"),
                stringMap(p.path("headers")),
                p.path("body").asText(null),
                p.path("response_path").asText(""),
                stringMap(p.path("field_map")),
                p.path("schedule_minutes").asInt(1440),
                p.path("schedule_seconds").isNumber() ? p.path("schedule_seconds").asInt() : null,
                p.path("enabled").asBoolean(false),
                p.path("schedule_time").asText(null),
                p.path("schedule_period").asText(null),
                p.path("schedule_day").isNumber() ? p.path("schedule_day").asInt() : null,
                p.path("schedule_trading_only").asBoolean(false),
                p.path("time_window_start").asText(null),
                p.path("time_window_end").asText(null),
                p.path("date_param").asText(null),
                p.path("date_format").asText("iso"),
                p.path("time_field").asText(null),
                p.path("since_param").asText(null),
                p.path("full_pull_after").asText(null),
                stringMap(p.path("auth")),
                p.path("timeout_seconds").asInt(DEFAULT_TIMEOUT_SECONDS),
                p.path("page_param").asText(null),
                p.path("page_size_param").asText(null),
                p.path("page_size").asInt(DEFAULT_PAGE_SIZE),
                p.path("page_start").asInt(DEFAULT_PAGE_START),
                p.path("max_pages").asInt(DEFAULT_MAX_PAGES),
                p.has("fanout") && !p.path("fanout").isNull(),
                p.path("last_run").asText(null));
    }

    private static Map<String, String> stringMap(JsonNode node) {
        if (!node.isObject() || node.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        node.properties().forEach(e -> out.put(e.getKey(), e.getValue().asText("")));
        return out;
    }

    // ── pull/test（不带日期参数，预览不落盘） ──

    public Map<String, Object> testPull(ExtDataStore.ExtConfigData config, PullConfig pull) {
        requireUrl(pull);
        if (pull.fanout()) {
            throw new IllegalArgumentException("两级拉取(fanout)配方本部署未移植；请改用单请求接口");
        }
        try {
            Object data = requestJson(pull, config.id(), null, Map.of());
            List<Map<String, Object>> rows = parseRows(data, pull);
            boolean hasSymbol = !rows.isEmpty() && rows.get(0).containsKey("symbol");
            List<Map<String, Object>> preview = new ArrayList<>();
            for (Map<String, Object> row : rows.subList(0, Math.min(5, rows.size()))) {
                Map<String, Object> mapped = new LinkedHashMap<>();
                row.forEach((k, v) -> mapped.put(pull.fieldMap().getOrDefault(k, k), v));
                preview.add(mapped);
            }
            return testResult(rows.size(), preview, hasSymbol);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("测试失败: " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> testResult(int totalRows,
                                                  List<Map<String, Object>> preview,
                                                  boolean hasSymbol) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("total_rows", totalRows);
        out.put("preview", preview);
        out.put("has_symbol", hasSymbol);
        return out;
    }

    // ── pull/run（拉取 + 落盘 + last_run 状态写回） ──

    /**
     * 手动拉取一次并写入（targetDate 缺省今天北京时间）。返回
     * {status, rows, date}；失败写回 last_status=error 后抛出。
     */
    public Map<String, Object> runPull(ExtDataStore.ExtConfigData config, LocalDate targetDate) {
        PullConfig pull = parsePull(config);
        requireUrl(pull);
        if (pull.fanout()) {
            throw new IllegalArgumentException("两级拉取(fanout)配方本部署未移植；请改用单请求接口");
        }
        LocalDate day = targetDate != null ? targetDate : LocalDate.now(CN_TZ);
        try {
            int n = fetchAndIngest(config, pull, day);
            writeBackRunState(config, "success", n + " rows @ " + day, n);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "ok");
            out.put("rows", n);
            out.put("date", day.toString());
            return out;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            writeBackRunState(config, "error", String.valueOf(e.getMessage()), 0);
            throw new IllegalStateException("拉取失败: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            writeBackRunState(config, "error", String.valueOf(e.getMessage()), 0);
            throw e;
        }
    }

    /** 拉取 + 解析 + 校验 + 落盘（上游 fetch_and_ingest 同构）。返回写入行数。 */
    public int fetchAndIngest(ExtDataStore.ExtConfigData config, PullConfig pull, LocalDate day)
            throws IOException, InterruptedException {
        List<Map<String, Object>> rows = fetchRowsForDate(config, pull, day, false);
        if (rows.isEmpty()) {
            throw new IllegalStateException("提取到的行数为 0");
        }
        return ingest(config, pull, rows, day);
    }

    /**
     * 按日期拉取行（不带落盘）。增量游标：配置 since_param/time_field 且本地
     * 分区在位时带 ?since=本地最大盘次（历史回补 dataDirless=false 恒全量）。
     */
    public List<Map<String, Object>> fetchRowsForDate(ExtDataStore.ExtConfigData config,
                                                      PullConfig pull, LocalDate day,
                                                      boolean withCursor)
            throws IOException, InterruptedException {
        String cursor = withCursor ? sinceCursor(config, pull, day) : null;
        Map<String, String> sinceExtra = cursor == null ? Map.of()
                : Map.of(pull.sinceParam(), cursor);

        List<Map<String, Object>> rows;
        if (pull.paged()) {
            rows = new ArrayList<>();
            int page = pull.pageStart();
            for (int i = 0; i < pull.maxPages(); i++) {
                Map<String, String> extra = new LinkedHashMap<>(sinceExtra);
                extra.put(pull.pageParam(), String.valueOf(page));
                if (pull.pageSizeParam() != null && pull.pageSize() > 0) {
                    extra.put(pull.pageSizeParam(), String.valueOf(pull.pageSize()));
                }
                Object data = requestJson(pull, config.id(), day, extra);
                List<Map<String, Object>> pageRows = parseRows(data, pull);
                if (pageRows.isEmpty()) {
                    break;
                }
                rows.addAll(pageRows);
                if (pull.pageSize() > 0 && pageRows.size() < pull.pageSize()) {
                    break;   // 短页 = 最后一页，免一次空请求
                }
                page++;
            }
            if (rows.size() >= (long) pull.maxPages() * Math.max(pull.pageSize(), 1)
                    && pull.pageSize() > 0) {
                log.warn("ext pull {}: 分页拉取达到 max_pages={} 上限, 结果可能不完整",
                        config.id(), pull.maxPages());
            }
        } else {
            Object data = requestJson(pull, config.id(), day,
                    sinceExtra.isEmpty() ? Map.of() : sinceExtra);
            rows = parseRows(data, pull);
        }
        validateRows(config, pull, rows, day);
        return rows;
    }

    // ── 响应解析与校验（上游 _extract_rows/_apply_field_map/契约校验直移） ──

    private List<Map<String, Object>> parseRows(Object data, PullConfig pull) {
        List<Map<String, Object>> extracted = extractRows(data, pull.responsePath());
        if (pull.fieldMap().isEmpty()) {
            return extracted;
        }
        List<Map<String, Object>> mapped = new ArrayList<>();
        for (Map<String, Object> row : extracted) {
            Map<String, Object> out = new LinkedHashMap<>();
            row.forEach((k, v) -> out.put(pull.fieldMap().getOrDefault(k, k), v));
            mapped.add(out);
        }
        return mapped;
    }

    /** dot-path 提取行数组（空 path = 根数组；中间值缺失 fail-closed）。 */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> extractRows(Object data, String path) {
        if (path == null || path.isEmpty()) {
            if (data instanceof List<?> list) {
                return (List<Map<String, Object>>) list;
            }
            throw new IllegalArgumentException("response_path 为空但响应不是数组");
        }
        Object current = data;
        for (String key : path.split("\\.")) {
            if (current instanceof Map<?, ?> map) {
                if (!map.containsKey(key)) {
                    throw new IllegalArgumentException(
                            "响应中不存在路径 '" + path + "'，缺失键 '" + key + "'");
                }
                current = map.get(key);
            } else if (current instanceof List<?> list) {
                try {
                    current = list.get(Integer.parseInt(key));
                } catch (NumberFormatException | IndexOutOfBoundsException e) {
                    throw new IllegalArgumentException("响应路径 '" + path + "' 解析失败: " + e);
                }
            } else {
                throw new IllegalArgumentException(
                        "响应路径 '" + path + "' 中间值不是 dict/list: "
                                + (current == null ? "null" : current.getClass().getSimpleName()));
            }
        }
        if (!(current instanceof List<?> list)) {
            throw new IllegalArgumentException("路径 '" + path + "' 指向的不是数组，而是 "
                    + (current == null ? "null" : current.getClass().getSimpleName()));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> row = new LinkedHashMap<>();
                map.forEach((k, v) -> row.put(String.valueOf(k), v));
                rows.add(row);
            } else {
                throw new IllegalArgumentException("响应行不是对象: " + item);
            }
        }
        return rows;
    }

    /**
     * 行校验（上游同款）：market_level 市场级表跳过标的校验；其余行首须含
     * symbol/code；date_param 已配置时响应 date（若提供）必须与请求日一致。
     */
    static void validateRows(ExtDataStore.ExtConfigData config, PullConfig pull,
                             List<Map<String, Object>> rows, LocalDate day) {
        boolean marketLevel = config.raw().path("market_level").asBoolean(false);
        if (marketLevel) {
            assertRowsDate(pull, rows, day);
            return;
        }
        if (!rows.isEmpty()) {
            Set<String> keys = rows.get(0).keySet();
            Set<String> mappedCols = new LinkedHashSet<>();
            JsonNode symbolMap = config.raw().path("symbol_map");
            JsonNode codeMap = config.raw().path("code_map");
            for (JsonNode m : new JsonNode[]{symbolMap, codeMap}) {
                if (m.isObject() && "mapped".equals(m.path("type").asText())
                        && !m.path("col").asText().isEmpty()) {
                    mappedCols.add(m.path("col").asText());
                }
            }
            boolean hasAny = keys.contains("symbol") || keys.contains("code")
                    || mappedCols.stream().anyMatch(keys::contains);
            if (!hasAny) {
                throw new IllegalArgumentException(
                        "数据行中缺少 symbol/code 字段，请配置字段映射或标的映射");
            }
        }
        assertRowsDate(pull, rows, day);
    }

    /** date_param 已配置时的响应日期一致性（金融契约，见类注释）。 */
    static void assertRowsDate(PullConfig pull, List<Map<String, Object>> rows, LocalDate day) {
        if (pull.dateParam() == null) {
            return;   // 快照接口无日期参数——响应日期本就可能落后，校验会误判
        }
        String want = day.toString();
        for (int i = 0; i < Math.min(20, rows.size()); i++) {
            Object raw = rows.get(i).get("date");
            if (raw == null) {
                continue;
            }
            String got = String.valueOf(raw);
            if (got.length() > 10) {
                got = got.substring(0, 10);
            }
            if (!got.equals(want)) {
                throw new IllegalArgumentException(
                        "接口返回的日期 '" + got + "' 与请求日期 " + want + " 不一致 "
                                + "(接口可能不支持日期参数), 已拒绝写入该分区");
            }
        }
    }

    // ── 鉴权（Key 在 secrets/env；三型 + 会话 Cookie 拒绝） ──

    /**
     * 鉴权注入（上游 _apply_auth 同构）：none 直通；bearer/header → 注入头；
     * query → ?param=key。Key 取本表专属字段或 key_ref 复用凭据。
     */
    String applyAuth(String configId, PullConfig pull, String url, Map<String, String> headers) {
        String authType = String.valueOf(
                pull.auth().getOrDefault("type", "none")).toLowerCase();
        if ("none".equals(authType)) {
            return url;
        }
        String keyRef = String.valueOf(pull.auth().getOrDefault("key_ref", "")).trim();
        String key;
        if (!keyRef.isEmpty()) {
            key = secrets.getEnvBacked(keyRef);
            if (key == null) {
                throw new IllegalStateException(
                        "已配置鉴权但未找到凭据 " + keyRef + " — 请在 设置 → 数据源 配置对应 API Key");
            }
        } else {
            key = secrets.getEnvBacked(ExtSecretsStore.extApiKeyField(configId));
            if (key == null) {
                throw new IllegalStateException("已配置 " + authType
                        + " 鉴权但未设置 API Key, 请在拉取设置中填写");
            }
        }
        String headerName = pull.auth().getOrDefault("header", "Authorization");
        String rejected = sessionCookieRejection(headerName, key);
        if (rejected != null) {
            throw new IllegalStateException(rejected);
        }
        switch (authType) {
            case "bearer" -> headers.put(headerName, "Bearer " + key);
            case "header" -> headers.put(headerName, key);
            case "query" -> {
                String name = pull.auth().getOrDefault("param", "token");
                String sep = url.contains("?") ? "&" : "?";
                url = url + sep + name + "="
                        + URLEncoder.encode(key, StandardCharsets.UTF_8);
            }
            default -> throw new IllegalStateException(
                    "未知鉴权类型: '" + authType + "' (可选 none/bearer/header/query)");
        }
        return url;
    }

    /** 会话 Cookie 当长期凭据的拒绝理由（上游 session_cookie_rejection 同文）。 */
    public static String sessionCookieRejection(String headerName, String key) {
        if (key == null || key.isEmpty()
                || !"cookie".equalsIgnoreCase(String.valueOf(headerName).trim())) {
            return null;
        }
        for (String item : key.split(";")) {
            String name = item.split("=", 2)[0].trim().toLowerCase();
            if (HUB_SESSION_COOKIES.contains(name)) {
                return "拉取鉴权不能使用管理后台会话 Cookie(" + name + "): 它有有效期, "
                        + "过期后定时拉取会全部失败, 换机器或重新部署也无法沿用。"
                        + "请改用服务方签发的 API Key(如 X-API-Key / Bearer), "
                        + "并在服务方后台把对应数据接口开放给该 Key。";
            }
        }
        return null;
    }

    // ── HTTP（UA 标识头 + 鉴权 + 401/403 友好错误） ──

    private Object requestJson(PullConfig pull, String configId, LocalDate day,
                               Map<String, String> extraParams)
            throws IOException, InterruptedException {
        String url = pull.url();
        if (day != null && pull.dateParam() != null) {
            String sep = url.contains("?") ? "&" : "?";
            url = url + sep + pull.dateParam() + "=" + formatDateValue(day, pull.dateFormat());
        }
        for (Map.Entry<String, String> e : extraParams.entrySet()) {
            String sep = url.contains("?") ? "&" : "?";
            url = url + sep + URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                    + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("User-Agent", "stock-analysis-trading-ext-pull");
        pull.headers().forEach((k, v) -> headers.put(k, v));
        url = applyAuth(configId, pull, url, headers);

        int timeout = pull.timeoutSeconds() > 0 ? pull.timeoutSeconds() : DEFAULT_TIMEOUT_SECONDS;
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeout));
        if ("POST".equalsIgnoreCase(pull.method()) && pull.body() != null && !pull.body().isEmpty()) {
            builder.POST(HttpRequest.BodyPublishers.ofString(pull.body(), StandardCharsets.UTF_8));
            if (headers.keySet().stream().noneMatch(k -> k.equalsIgnoreCase("content-type"))) {
                headers.put("Content-Type", "application/json");
            }
        } else {
            builder.GET();
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            builder.header(e.getKey(), e.getValue());
        }
        HttpResponse<String> resp = HttpClient.newHttpClient()
                .send(builder.build(), HttpResponse.BodyHandlers.ofString());
        int status = resp.statusCode();
        if (status == 401 || status == 403) {
            String detail = resp.body() == null ? "" : resp.body().strip();
            throw new IllegalStateException("鉴权被拒绝 (HTTP " + status + "): "
                    + (detail.isEmpty() ? "无响应体" : detail.substring(0, Math.min(160, detail.length())))
                    + " — 请确认使用服务方签发的 API Key, 且该 Key 已被授权访问此接口");
        }
        if (status == 404) {
            throw new HttpStatusException(404, "HTTP 404: " + url);
        }
        if (status == 429) {
            throw new HttpStatusException(429, "HTTP 429 (限流): " + url);
        }
        if (status >= 300) {
            throw new IllegalStateException("HTTP " + status + ": " + url);
        }
        try {
            return JSON.readValue(resp.body(), Object.class);
        } catch (IOException e) {
            throw new IllegalStateException("响应不是有效 JSON: " + e.getMessage(), e);
        }
    }

    /** 保留状态码的 HTTP 异常（回补链按 404/429 分流）。 */
    public static final class HttpStatusException extends RuntimeException {
        final int status;

        public HttpStatusException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /** 日期参数值序列化（iso/compact/ts_s/ts_ms；未知回退 iso）。 */
    static String formatDateValue(LocalDate day, String format) {
        return switch (format == null ? "iso" : format) {
            case "compact" -> day.format(DateTimeFormatter.ofPattern("yyyyMMdd"));
            case "ts_s" -> String.valueOf(day.atStartOfDay(CN_TZ).toEpochSecond());
            case "ts_ms" -> String.valueOf(day.atStartOfDay(CN_TZ).toInstant().toEpochMilli());
            default -> day.toString();
        };
    }

    // ── 增量游标 ──

    /** 目标日本地分区 time_field 列最大值（字符串化）；缺口感知回退全量。 */
    private String sinceCursor(ExtDataStore.ExtConfigData config, PullConfig pull, LocalDate day) {
        if (pull.sinceParam() == null || pull.timeField() == null || pull.fanout()) {
            return null;
        }
        if (!"timeseries".equals(config.mode())) {
            return null;
        }
        // 全量兜底（bf7766918）：过了兜底时刻本轮不带 since——每天一次整日重拉
        // 修复增量漂移，兜底时刻前维持增量（上游 since_cursor 同式短路）
        if (pull.fullPullDue(ZonedDateTime.now(CN_TZ))) {
            return null;
        }
        try {
            List<Map<String, Object>> rows = store.readRows(config.id(), config.mode(), day.toString());
            String max = null;
            for (Map<String, Object> row : rows) {
                Object v = row.get(pull.timeField());
                if (v == null) {
                    continue;
                }
                String s = String.valueOf(v).trim();
                if (!s.isEmpty() && (max == null || s.compareTo(max) > 0)) {
                    max = s;
                }
            }
            return max;
        } catch (RuntimeException e) {
            return null;   // 列缺失/文件损坏 → 全量，不阻断拉取
        }
    }

    // ── 落盘（复用 ExtDataFileExe 链：映射归一 + 合并去重） ──

    private int ingest(ExtDataStore.ExtConfigData config, PullConfig pull,
                       List<Map<String, Object>> rows, LocalDate day) {
        List<String> fieldOrder = fieldOrder(config, rows);
        List<Map<String, Object>> prepared = fileExe.prepareRows(config, rows);
        // 统一走 write 链：timeseries → 该日分区合并去重；snapshot → 覆盖写
        // （ExtDataFileExe.write 对 snapshot 模式忽略 date 直写 part.parquet）
        return fileExe.ingestTimeseries(config, fieldOrder, prepared, day.toString());
    }

    /**
     * 列序 = config fields 声明序 + 行内新增键（首现行序）——上游 polars 从响应
     * 推断 schema，稀疏字段跨快照出现也不丢列；本仓写盘需显式列序，取并集。
     */
    static List<String> fieldOrder(ExtDataStore.ExtConfigData config,
                                   List<Map<String, Object>> rows) {
        LinkedHashSet<String> order = new LinkedHashSet<>();
        JsonNode fields = config.raw().path("fields");
        if (fields.isArray()) {
            for (JsonNode f : fields) {
                String name = f.path("name").asText("");
                if (!name.isEmpty()) {
                    order.add(name);
                }
            }
        }
        for (Map<String, Object> row : rows) {
            order.addAll(row.keySet());
        }
        return new ArrayList<>(order);
    }

    // ── backfill（按本地交易日逐日回补；幂等跳过已有分区） ──

    /**
     * 历史回补（上游 backfill_history 同构）：timeseries + date_param 前置；
     * 交易日 = 本地 enriched 分区日历；单日失败不中断；404 = 该日无数据；
     * 429 退避重试一次、连续 3 日中止（幂等，重跑续补）；日间隔 0.3s 限速。
     */
    public Map<String, Object> backfill(ExtDataStore.ExtConfigData config,
                                        PullConfig pull, LocalDate start, LocalDate end) {
        if (!"timeseries".equals(config.mode())) {
            throw new IllegalArgumentException("仅 timeseries 模式支持历史回补 (snapshot 无历史概念)");
        }
        requireUrl(pull);
        if (pull.dateParam() == null) {
            throw new IllegalArgumentException(
                    "接口未配置日期参数 (date_param) —— 需接口支持 ?日期参数= 历史查询");
        }
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("开始日期不能晚于结束日期");
        }
        if ((end.toEpochDay() - start.toEpochDay() + 1) > MAX_BACKFILL_DAYS) {
            throw new IllegalArgumentException("单次回补上限 " + MAX_BACKFILL_DAYS + " 天, 请分段执行");
        }
        // 交易日历：enriched 分区日 ∩ [start, end]
        TreeSet<LocalDate> days = new TreeSet<>();
        for (LocalDate d : enrichedRepository.partitionDatesDesc()) {
            if (!d.isBefore(start) && !d.isAfter(end)) {
                days.add(d);
            }
        }
        if (days.isEmpty()) {
            throw new IllegalArgumentException("范围内无本地交易日 (需先同步日K以确定交易日历)");
        }
        int fetched = 0;
        int skipped = 0;
        int empty = 0;
        int rowsWritten = 0;
        List<Map<String, Object>> failed = new ArrayList<>();
        int consecutive429 = 0;
        List<LocalDate> dayList = new ArrayList<>(days);
        for (int i = 0; i < dayList.size(); i++) {
            LocalDate day = dayList.get(i);
            if (store.partitionDates(config.id()).contains(day.toString())) {
                skipped++;   // 幂等：已有分区跳过（上游 _day_partition.exists() 同语义）
                continue;
            }
            try {
                List<Map<String, Object>> rows = fetchRowsForDate(config, pull, day, false);
                consecutive429 = 0;
                if (rows.isEmpty()) {
                    empty++;
                } else {
                    rowsWritten += ingest(config, pull, rows, day);
                    fetched++;
                }
            } catch (HttpStatusException e) {
                if (e.status() == 404) {
                    empty++;   // 该日无快照（上游接口契约），非错误
                } else if (e.status() == 429) {
                    consecutive429++;
                    if (consecutive429 >= BACKFILL_MAX_CONSECUTIVE_429) {
                        for (LocalDate rest : dayList.subList(i, dayList.size())) {
                            failed.add(Map.of("date", rest.toString(),
                                    "reason", "限流中止 (429), 稍后重跑回补可自动续补剩余日期"));
                        }
                        break;
                    }
                    try {
                        Thread.sleep(BACKFILL_429_WAIT_MS);
                        List<Map<String, Object>> rows = fetchRowsForDate(config, pull, day, false);
                        consecutive429 = 0;
                        if (rows.isEmpty()) {
                            empty++;
                        } else {
                            rowsWritten += ingest(config, pull, rows, day);
                            fetched++;
                        }
                    } catch (HttpStatusException e2) {
                        if (e2.status() == 404) {
                            empty++;
                        } else {
                            failed.add(Map.of("date", day.toString(),
                                    "reason", shorten(e2.getMessage())));
                        }
                    } catch (InterruptedException | IOException | RuntimeException e2) {
                        if (e2 instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                            return backfillResult(dayList.size(), fetched, skipped, empty,
                                    rowsWritten, failed);
                        }
                        failed.add(Map.of("date", day.toString(), "reason", shorten(e2.getMessage())));
                    }
                } else {
                    failed.add(Map.of("date", day.toString(), "reason", shorten(e.getMessage())));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return backfillResult(dayList.size(), fetched, skipped, empty, rowsWritten, failed);
            } catch (IOException | RuntimeException e) {
                failed.add(Map.of("date", day.toString(), "reason", shorten(e.getMessage())));
            }
            if (i + 1 < dayList.size()) {
                try {
                    Thread.sleep(BACKFILL_DAY_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return backfillResult(dayList.size(), fetched, skipped, empty, rowsWritten, failed);
                }
            }
        }
        return backfillResult(dayList.size(), fetched, skipped, empty, rowsWritten, failed);
    }

    private static Map<String, Object> backfillResult(int totalDays, int fetched, int skipped,
                                                      int empty, int rowsWritten,
                                                      List<Map<String, Object>> failed) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("total_days", totalDays);
        out.put("fetched", fetched);
        out.put("skipped_existing", skipped);
        out.put("empty", empty);
        out.put("failed", failed);
        out.put("rows_written", rowsWritten);
        return out;
    }

    private static String shorten(String message) {
        String text = message == null ? "unknown" : message;
        return text.length() > 200 ? text.substring(0, 200) : text;
    }

    private static void requireUrl(PullConfig pull) {
        if (pull.url() == null || pull.url().isBlank()) {
            throw new IllegalArgumentException("拉取未配置或 URL 为空");
        }
    }

    // ── last_run 状态写回（前端「上次执行」面板消费） ──

    /**
     * 执行状态写回 config.json 的 pull 节点（last_run UTC ISO / last_status /
     * last_message 截 200 / last_rows）——保留文档其余键（上游同语义）。
     */
    public void writeBackRunState(ExtDataStore.ExtConfigData config, String status,
                                  String message, int rows) {
        try {
            JsonNode raw = store.rawConfig(config.id()).orElse(null);
            if (raw == null) {
                return;
            }
            ObjectNodeMutable mutable = new ObjectNodeMutable(JSON, raw);
            mutable.put("/pull/last_run", LocalDateTime.now(ZoneId.of("UTC"))
                    .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + "Z");
            mutable.put("/pull/last_status", status);
            mutable.put("/pull/last_message", shorten(message));
            mutable.put("/pull/last_rows", rows);
            store.writeConfig(config.id(),
                    JSON.convertValue(raw, new TypeReference<>() {
                    }));
        } catch (RuntimeException e) {
            log.warn("ext pull state writeback failed: {}", e.toString());
        }
    }

    /** ObjectNode 点路径写入小助手（中间节点缺则建）。 */
    private static final class ObjectNodeMutable {
        private final ObjectNode root;
        private final ObjectMapper mapper;

        ObjectNodeMutable(ObjectMapper mapper, JsonNode root) {
            this.mapper = mapper;
            this.root = (ObjectNode) root;
        }

        void put(String dotPath, Object value) {
            String[] keys = dotPath.replaceFirst("^/", "").split("/");
            ObjectNode node = root;
            for (int i = 0; i < keys.length - 1; i++) {
                JsonNode next = node.get(keys[i]);
                ObjectNode child =
                        next instanceof ObjectNode obj
                                ? obj : mapper.createObjectNode();
                if (child != next) {
                    node.set(keys[i], child);
                }
                node = child;
            }
            String last = keys[keys.length - 1];
            if (value == null) {
                node.putNull(last);
            } else if (value instanceof Integer i) {
                node.put(last, i);
            } else {
                node.put(last, String.valueOf(value));
            }
        }
    }
}
