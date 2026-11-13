package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.market.executor.ExtPresetFetchExe;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 扩展数据端点（概念/行业分析页数据面，对照上游 {@code app/api/ext_data.py} 移植）。
 *
 * <p><b>已实现（真数据面）</b>：配置列表/新建/编辑/删除、行明细（instruments 真名
 * enrich）、维度成员、字段 schema、JSON 批量写入（ingest）、字段取值枚举、URL 探测、
 * 内置预设手动拉取；本地面（2026-11-13 撤 EXTDATA-501）：CSV / Excel 上传
 * （Apache POI）、字段探测、时序分区布局与序列查询（intraday/daily）、代码格式修复、
 * 板块等权分时（成分股 × 当日分钟K + 前一交易日收盘基准）；拉取族（2026-11-14
 * 撤 EXTDATA-501 余面，checkpoint §十四）：{@code pull} 配置 / api-key（secrets.json
 * 脱敏存取）/ pull/test（预览不落盘）/ pull/run（手动拉取 + last_run 状态写回）/
 * backfill（本地交易日逐日回补）+ {@code ExtPullScheduler} 定时调度（间隔制与
 * 固定时刻双模式）。
 *
 * <p><b>如实拒绝（需要本仓不存在的子系统）</b>：两级拉取（fanout 目录→明细配方，
 * 上游特定数据服务形态）——配置了 fanout 的 pull 在 test/run 侧拒绝并指明。
 */
@RestController
@RequestMapping("/api/ext-data")
public class ExtDataTspController {

    /** 成员匹配分隔类（上游 _DIMENSION_SEPARATOR_CLASS，含 "-" 行业层级）。 */
    private static final Pattern SEP_BOUNDARY = Pattern.compile("(^|[、,，;；|/\\s-])%s($|[、,，;；|/\\s-])");

    /**
     * 拒绝类错误码：需要本仓不存在的子系统。走 {@code BizException} 而非
     * {@code ResponseStatusException}——后者被 Spring 默认处理器接管、**不返回 message**，
     * 前端只剩「400 Bad Request」，用户不知道缺的是什么。
     */
    private static final String UNSUPPORTED = "EXTDATA-501";
    /** 形状/参数不合法（fail-closed，不做静默修正）。 */
    private static final String BAD_SHAPE = "EXTDATA-002";

    private final ExtDataStore store;
    private final ExtPresetFetchExe presetFetch;
    private final ParquetInstrumentsRepository instruments;
    private final com.cosine.stock.app.market.executor.ExtDataFileExe fileExe;
    private final com.cosine.stock.app.market.executor.ExtDataSeriesExe seriesExe;
    private final com.cosine.stock.app.market.executor.DimensionIntradayExe dimensionIntradayExe;
    private final com.cosine.stock.app.market.executor.ExtPullService extPullService;
    private final com.cosine.stock.app.market.executor.ExtPullScheduler pullScheduler;
    private final com.cosine.stock.infrastructure.storage.market.ExtSecretsStore secrets;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    public ExtDataTspController(ExtDataStore store, ExtPresetFetchExe presetFetch,
                                ParquetInstrumentsRepository instruments,
                                com.cosine.stock.app.market.executor.ExtDataFileExe fileExe,
                                com.cosine.stock.app.market.executor.ExtDataSeriesExe seriesExe,
                                com.cosine.stock.app.market.executor.DimensionIntradayExe dimensionIntradayExe,
                                com.cosine.stock.app.market.executor.ExtPullService extPullService,
                                com.cosine.stock.app.market.executor.ExtPullScheduler pullScheduler,
                                com.cosine.stock.infrastructure.storage.market.ExtSecretsStore secrets) {
        this.store = store;
        this.presetFetch = presetFetch;
        this.instruments = instruments;
        this.fileExe = fileExe;
        this.seriesExe = seriesExe;
        this.dimensionIntradayExe = dimensionIntradayExe;
        this.extPullService = extPullService;
        this.pullScheduler = pullScheduler;
        this.secrets = secrets;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper VALUE_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** JsonNode → 纯 Map/List（Jackson 2 节点直入响应会被 Jackson 3 按 bean 属性展开）。 */
    private static Object plain(Object node) {
        if (node instanceof com.fasterxml.jackson.databind.JsonNode n) {
            return VALUE_MAPPER.convertValue(n, Object.class);
        }
        return node;
    }

    /** GET /api/ext-data：{items: [config + latest_sync_date + date_range]}。 */
    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ExtDataStore.ExtConfigData c : store.list()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.id());
            item.put("label", c.label());
            item.put("mode", c.mode());
            item.put("fields", plain(c.raw().path("fields")));
            item.put("description", c.description());
            item.put("symbol_map", plain(c.raw().path("symbol_map")));
            item.put("code_map", plain(c.raw().path("code_map")));
            item.put("created_at", c.raw().path("created_at").asText(null));
            item.put("updated_at", c.raw().path("updated_at").asText(null));
            item.put("pull", plain(c.raw().path("pull")));
            item.put("latest_sync_date", store.latestDataDate(c.id(), c.mode()));
            item.put("date_range", null);
            items.add(item);
        }
        return Map.of("items", items);
    }

    /** POST /api/ext-data/presets/{id}/fetch：手动拉取（「获取数据」按钮）。 */
    @PostMapping("/presets/{configId}/fetch")
    public Map<String, Object> fetchPreset(@PathVariable String configId) {
        if (!presetFetch.isPreset(configId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未知的内置预设: " + configId);
        }
        try {
            int n = presetFetch.fetch(configId);
            return Map.of("status", "ok", "rows", n);
        } catch (IllegalStateException e) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "拉取失败: " + e.getMessage());
        }
    }

    /** GET /api/ext-data/{id}/rows：明细（instruments 真名 enrich；limit 1..20000）。 */
    @GetMapping("/{configId}/rows")
    public Map<String, Object> rows(
            @PathVariable String configId,
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(required = false) String columns,
            @RequestParam(defaultValue = "1000") int limit) {
        ExtDataStore.ExtConfigData config = require(configId);
        List<Map<String, Object>> all = store.readRows(configId, config.mode(), date);
        enrichNames(all);
        String activeDate = store.latestDataDate(configId, config.mode());

        String requested = columns == null ? "" : columns.trim();
        if (!requested.isEmpty()) {
            List<String> keep = new ArrayList<>(List.of("symbol", "code", "name"));
            for (String c : requested.split(",")) {
                String col = c.trim();
                if (!col.isEmpty()) {
                    keep.add(col);
                }
            }
            all = all.stream().map(row -> {
                Map<String, Object> filtered = new LinkedHashMap<>();
                for (String col : keep) {
                    if (row.containsKey(col)) {
                        filtered.put(col, row.get(col));
                    }
                }
                return filtered;
            }).toList();
        }
        int capped = Math.max(1, Math.min(limit, 20000));
        int total = all.size();
        List<Map<String, Object>> page = total > capped ? all.subList(0, capped) : all;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", config.id());
        body.put("label", config.label());
        body.put("mode", config.mode());
        body.put("date", activeDate);
        body.put("total", total);
        body.put("limit", capped);
        body.put("fields", plain(config.raw().path("fields")));
        body.put("rows", page);
        return body;
    }

    /**
     * GET /api/ext-data/{id}/dimension-members：按维度标签完整匹配成分股
     * （分隔符边界防「人工智能」误命中「人工智能体」；name/symbol 兜底链对齐上游）。
     */
    @GetMapping("/{configId}/dimension-members")
    public Map<String, Object> dimensionMembers(
            @PathVariable String configId,
            @RequestParam String field,
            @RequestParam String value,
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(defaultValue = "1000") int limit) {
        ExtDataStore.ExtConfigData dimConfig = require(configId);
        String normalized = value == null ? "" : value.trim();
        if (field == null || field.isBlank()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "字段不能为空");
        }
        if (normalized.isEmpty()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "标签值不能为空");
        }
        Pattern pattern = Pattern.compile(
                "(^|[、,，;；|/\\s-])" + Pattern.quote(normalized) + "($|[、,，;；|/\\s-])");

        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> row : store.readRows(configId, dimConfig.mode(), date)) {
            Object dim = row.get(field);
            if (dim != null && pattern.matcher(String.valueOf(dim)).find()) {
                matched.add(row);
            }
        }
        enrichNames(matched);
        int capped = Math.max(1, Math.min(limit, 10000));
        int total = matched.size();
        List<Map<String, Object>> page = total > capped ? matched.subList(0, capped) : matched;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", configId);
        body.put("date", store.latestDataDate(configId, dimConfig.mode()));
        body.put("field", field);
        body.put("value", normalized);
        body.put("total", total);
        body.put("limit", capped);
        body.put("rows", page);
        return body;
    }

    /** GET /api/ext-data/schema-all：全配置的字段 schema（分析页配置构建器消费）。 */
    @GetMapping("/schema-all")
    public Map<String, Object> schemaAll() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ExtDataStore.ExtConfigData c : store.list()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.id());
            item.put("label", c.label());
            item.put("mode", c.mode());
            item.put("fields", plain(c.raw().path("fields")));
            item.put("latest_sync_date", store.latestSyncDate(c.id()));
            items.add(item);
        }
        return Map.of("items", items);
    }

    /** POST /api/ext-data/detect-url：拉取 URL 可达性探测（真发请求，30s 超时）。 */
    @PostMapping("/detect-url")
    public Map<String, Object> detectUrl(@org.springframework.web.bind.annotation.RequestBody
                                                 Map<String, Object> body) {
        String url = body == null ? "" : String.valueOf(body.getOrDefault("url", ""));
        if (url.isBlank()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "url is required");
        }
        try {
            var resp = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                            .timeout(java.time.Duration.ofSeconds(30))
                            .header("Accept", "application/json")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", resp.statusCode() == 200);
            out.put("status", resp.statusCode());
            String bodyText = resp.body();
            out.put("preview", bodyText.substring(0, Math.min(200, bodyText.length())));
            return out;
        } catch (Exception e) {
            return Map.of("ok", false, "status", 0, "preview",
                    String.valueOf(e.getMessage()));
        }
    }

    private ExtDataStore.ExtConfigData require(String configId) {
        if (configId == null || !ExtDataStore.VALID_ID.matcher(configId).matches()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "非法 config_id");
        }
        return store.get(configId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "配置 '" + configId + "' 不存在"));
    }

    // ── 配置 CRUD（上游 create_config / update_config / delete_config / 单表导出）──

    /**
     * POST /api/ext-data：新建扩展表（上游 {@code create_config}）。
     *
     * <p>前端「新建扩展表」对话框的提交口。id 已存在 → 400（上游同语义，
     * 不静默覆盖用户既有数据）。
     */
    @PostMapping
    public Map<String, Object> create(@org.springframework.web.bind.annotation.RequestBody
                                              Map<String, Object> body) {
        String id = str(body, "id");
        if (!ExtDataStore.VALID_ID.matcher(id).matches()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "扩展标识只允许英文字母、数字和下划线");
        }
        if (store.get(id).isPresent()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "配置 '" + id + "' 已存在");
        }
        Map<String, Object> config = normalizeConfig(id, body, null);
        store.writeConfig(id, config);
        return config;
    }

    /** PUT /api/ext-data/{id}：编辑表定义（上游 {@code update_config}，只覆盖提交的字段）。 */
    @org.springframework.web.bind.annotation.PutMapping("/{configId}")
    public Map<String, Object> update(@PathVariable String configId,
                                      @org.springframework.web.bind.annotation.RequestBody
                                              Map<String, Object> body) {
        require(configId);
        Map<String, Object> merged = asMap(plain(store.rawConfig(configId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "配置 '" + configId + "' 不存在"))));
        Map<String, Object> config = normalizeConfig(configId, body, merged);
        store.writeConfig(configId, config);
        return config;
    }

    /** DELETE /api/ext-data/{id}：删除配置（含数据目录）。 */
    @org.springframework.web.bind.annotation.DeleteMapping("/{configId}")
    public Map<String, Object> delete(@PathVariable String configId) {
        require(configId);
        if (!store.deleteConfig(configId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "配置 '" + configId + "' 不存在");
        }
        return Map.of("status", "deleted");
    }

    /**
     * GET /api/ext-data/{id}/config/export：导出单表配置（ZIP，**不含数据与凭据**）。
     *
     * <p>上游用 {@code zipfile} 打 {@code manifest.json + ext_data/{id}/config.json}，
     * 并剥离 URL/请求头/请求体里的凭据。本仓无密钥库，所有凭据都不在 config.json 里
     * （pull.api_key 从来不入文件），但仍按上游口径剥掉 URL 上的敏感 query 参数。
     */
    @GetMapping("/{configId}/config/export")
    public org.springframework.http.ResponseEntity<byte[]> exportConfig(@PathVariable String configId) {
        require(configId);
        var raw = store.rawConfig(configId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "配置 '" + configId + "' 不存在"));
        Map<String, Object> config = new java.util.LinkedHashMap<>(asMap(plain(raw)));
        sanitizeForExport(config);

        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("format", "tsp-config-backup");
            manifest.put("version", 1);
            manifest.put("package_type", "ext-data-config");
            manifest.put("include_secrets", false);
            manifest.put("categories", List.of(Map.of("key", "ext_data", "label", "扩展数据集配置", "count", 1)));
            manifest.put("warnings", List.of());
            putZipEntry(zip, "manifest.json", toJson(manifest));
            putZipEntry(zip, "ext_data/" + configId + "/config.json", toJson(config));
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "配置打包失败");
        }
        String filename = "tsp-ext-data-" + configId + ".zip";
        return org.springframework.http.ResponseEntity.ok()
                .header("Content-Type", "application/zip")
                .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                .body(bytes.toByteArray());
    }

    /**
     * POST /api/ext-data/config/inspect：解析配置包（预览 + 重名提示），**不落盘**。
     *
     * <p>上游 {@code ext_config_transfer.inspect_config} 的对偶。预检三件事：
     * 包结构（manifest + 一张表）、标识一致性、本机是否已有同名表（前端据此建议
     * {@code _copy} 后缀）。
     */
    @PostMapping("/config/inspect")
    public Map<String, Object> inspectConfigPackage(
            @RequestParam(value = "file", required = false) org.springframework.web.multipart.MultipartFile file) {
        Map<String, Object> config = readConfigPackage(file);
        Map<String, Object> pull = asMap(config.get("pull"));
        Object fields = config.get("fields");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", config.get("id"));
        body.put("label", config.get("label"));
        body.put("mode", config.get("mode"));
        body.put("fields", fields);
        body.put("field_count", fields instanceof List<?> l ? l.size() : 0);
        body.put("conflict", store.get(String.valueOf(config.get("id"))).isPresent());
        body.put("requires_key", !"none".equals(String.valueOf(asMap(pull.get("auth")).getOrDefault("type", "none"))));
        body.put("has_pull", !pull.isEmpty());
        body.put("pull_url", pull.get("url"));
        body.put("pull_method", pull.get("method"));
        body.put("warnings", List.of());
        return body;
    }

    /**
     * POST /api/ext-data/config/import：导入配置包（**只创建新表，不覆盖**）。
     *
     * <p>冲突 → 409（上游 {@code FileExistsError} 同语义）：现有配置、数据、Key 均保留。
     * 导入的拉取配置一律 {@code enabled=false}——上游注释明确「新表默认关闭，
     * 接收方显式保存启用配置后才开始调度」。
     */
    @PostMapping("/config/import")
    public Map<String, Object> importConfigPackage(
            @RequestParam(value = "file", required = false) org.springframework.web.multipart.MultipartFile file,
            @RequestParam(value = "config_id", required = false) String configId) {
        Map<String, Object> config = readConfigPackage(file);
        String id = configId == null || configId.isBlank()
                ? String.valueOf(config.get("id")) : configId.trim();
        if (!ExtDataStore.VALID_ID.matcher(id).matches()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "导入标识只允许 1–64 位英文字母、数字和下划线");
        }
        if (store.get(id).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "该标识已存在，请修改导入标识；现有配置、数据和 Key 均保留");
        }
        config.put("id", id);
        // 导入表的定时拉取恒关闭（上游注释同口径）
        if (config.get("pull") instanceof Map<?, ?> p && !p.isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> pull = new java.util.LinkedHashMap<>((Map<String, Object>) p);
            pull.put("enabled", false);
            pull.put("last_run", null);
            pull.put("last_status", null);
            pull.put("last_message", null);
            pull.put("last_rows", null);
            pull.put("next_run", null);
            config.put("pull", pull);
        }
        store.writeConfig(id, config);
        return config;
    }

    /** GET /api/ext-data/{id}/values：字段取值枚举（去重 + 计数，按次数降序）。 */
    @GetMapping("/{configId}/values")
    public Map<String, Object> values(
            @PathVariable String configId,
            @RequestParam String field,
            @RequestParam(defaultValue = "200") int limit) {
        ExtDataStore.ExtConfigData config = require(configId);
        List<Map<String, Object>> rows = store.readRows(configId, config.mode(), null);
        boolean present = rows.stream().anyMatch(r -> r.containsKey(field));
        if (!present) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "字段不存在: " + field);
        }
        int capped = Math.max(1, Math.min(limit, 1000));
        // LinkedHashMap 保插入序，最后按 count 降序 + 值升序排（上游 sort(["len", field], descending=[True, False])）
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object v = row.get(field);
            if (v == null) {
                continue;
            }
            counts.merge(String.valueOf(v), 1, Integer::sum);
        }
        List<Map<String, Object>> values = counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(capped)
                .map(e -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("value", e.getKey());
                    item.put("count", e.getValue());
                    return item;
                })
                .toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", config.id());
        body.put("field", field);
        body.put("date", store.latestDataDate(configId, config.mode()));
        body.put("total", rows.size());
        body.put("distinct", counts.size());
        body.put("values", values);
        return body;
    }

    /**
     * POST /api/ext-data/{id}/ingest：JSON 批量写入（上游 {@code ingest_data}）。
     *
     * <p>校验口径逐条对齐上游：非市场级表逐行必带 {@code symbol}；配置声明的字段
     * 逐行必填；{@code date} 缺省取北京当天。写入形态随表：snapshot 覆盖写整表；
     * timeseries 写该日分区并与已有行按 symbol(+time_field) 合并去重（同日多盘叠加）。
     */
    @PostMapping("/{configId}/ingest")
    public Map<String, Object> ingest(@PathVariable String configId,
                                      @org.springframework.web.bind.annotation.RequestBody
                                              Map<String, Object> body) {
        ExtDataStore.ExtConfigData config = require(configId);
        Object rawRows = body == null ? null : body.get("rows");
        if (!(rawRows instanceof List<?> list) || list.isEmpty()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "rows 不能为空");
        }
        List<String> configured = configuredFields(config);
        boolean marketLevel = Boolean.TRUE.equals(
                plain(config.raw().path("market_level")) instanceof Boolean b ? b : null);

        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof Map<?, ?> raw)) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "第 " + (i + 1) + " 行不是对象");
            }
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            raw.forEach((k, v) -> row.put(String.valueOf(k), v));
            if (!marketLevel && !row.containsKey("symbol")) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "第 " + (i + 1) + " 行缺少 symbol 字段");
            }
            List<String> missing = configured.stream()
                    .filter(f -> !"symbol".equals(f) && !row.containsKey(f))
                    .toList();
            if (!missing.isEmpty()) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "第 " + (i + 1) + " 行缺少字段: " + String.join(", ", missing));
            }
            rows.add(row);
        }
        boolean timeseries = "timeseries".equals(config.mode());
        rows = fileExe.prepareRows(config, rows);   // symbol/code 映射 + 归一（上游同口径）
        String day = timeseries ? partitionDate(body.get("date")) : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        if (timeseries) {
            out.put("rows", fileExe.ingestTimeseries(config, configured, rows, day));
            out.put("date", day);
        } else {
            out.put("rows", store.writeSnapshotRows(configId, configured, rows));
            out.put("date", store.latestSyncDate(configId));
        }
        return out;
    }

    /** ingest 的 date 入参：缺省北京今日；非 ISO → 400（分区名拼路径，必须先校验）。 */
    private static String partitionDate(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) {
            return java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString();
        }
        String value = String.valueOf(raw).trim();
        try {
            var day = java.time.LocalDate.parse(value);
            if (!day.toString().equals(value)) {
                throw new IllegalArgumentException();
            }
            return value;
        } catch (RuntimeException e) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "日期格式错误: " + value);
        }
    }

    // ── 拉取族（2026-11-14 真做，checkpoint §十四；上游 api/ext_data.py pull 族直移） ──

    /**
     * PUT /{configId}/pull：配置（或更新）定时拉取。字段白名单逐键写入（未知键
     * 丢弃，上游 PullConfigReq 同口径）；last_run/last_status 等执行态键保留；
     * auth 缺省沿用旧配置（key_ref 丢失防护），关闭鉴权需显式传 {"type":"none"}；
     * 保存后调度器即时刷新。返回 {status, pull}。
     */
    @org.springframework.web.bind.annotation.PutMapping("/{configId}/pull")
    public Map<String, Object> configurePull(@PathVariable String configId,
                                             @org.springframework.web.bind.annotation.RequestBody
                                             Map<String, Object> body) {
        ExtDataStore.ExtConfigData config = require(configId);
        // 注意 String.valueOf(null) = "null"：缺键必须显式判 null（CI 实测绕过）
        if (body == null || body.get("url") == null
                || String.valueOf(body.get("url")).isBlank()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "url is required");
        }
        com.fasterxml.jackson.databind.node.ObjectNode raw =
                (com.fasterxml.jackson.databind.node.ObjectNode) store.rawConfig(configId).orElseThrow();
        com.fasterxml.jackson.databind.node.ObjectNode oldPull = raw.path("pull").isObject()
                ? (com.fasterxml.jackson.databind.node.ObjectNode) raw.path("pull") : JSON.createObjectNode();
        com.fasterxml.jackson.databind.node.ObjectNode pullNode = oldPull.deepCopy();
        for (String key : new String[]{"url", "method", "body", "response_path", "headers",
                "field_map", "schedule_minutes", "schedule_seconds", "enabled", "schedule_time",
                "schedule_period", "schedule_day", "schedule_trading_only", "time_window_start",
                "time_window_end", "date_param", "date_format", "time_field", "since_param",
                "timeout_seconds", "page_param", "page_size_param", "page_size", "page_start",
                "max_pages"}) {
            if (body.containsKey(key)) {
                pullNode.set(key, JSON.valueToTree(body.get(key)));
            }
        }
        // auth：缺省沿用旧值；显式传 = 覆盖（key_ref 丢失防护：新值没带而旧值有 → 沿用）
        if (body.containsKey("auth")) {
            Object authBody = body.get("auth");
            if (authBody instanceof Map<?, ?> authMap) {
                com.fasterxml.jackson.databind.node.ObjectNode newAuth = JSON.createObjectNode();
                authMap.forEach((k, v) -> newAuth.set(String.valueOf(k), JSON.valueToTree(v)));
                if (oldPull.path("auth").hasNonNull("key_ref")
                        && !newAuth.hasNonNull("key_ref")) {
                    newAuth.set("key_ref", oldPull.path("auth").get("key_ref"));
                }
                pullNode.set("auth", newAuth);
            } else if (authBody == null) {
                pullNode.set("auth", JSON.nullNode());
            }
        }
        Map<String, Object> doc = JSON.convertValue(raw.set("pull", pullNode),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                });
        store.writeConfig(configId, doc);
        pullScheduler.refresh();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("pull", plain(pullNode));
        return out;
    }

    /** GET /{configId}/api-key：只回脱敏值与 key_set，不回明文。 */
    @GetMapping("/{configId}/api-key")
    public Map<String, Object> pullApiKey(@PathVariable String configId) {
        require(configId);
        String key = secrets.getEnvBacked(com.cosine.stock.infrastructure.storage.market
                .ExtSecretsStore.extApiKeyField(configId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key_set", key != null && !key.isEmpty());
        out.put("masked_key", key == null ? "" : com.cosine.stock.infrastructure.storage.market
                .ExtSecretsStore.mask(key));
        return out;
    }

    /** PUT /{configId}/api-key：设置（空串清除）拉取 API Key（存 secrets.json）。 */
    @org.springframework.web.bind.annotation.PutMapping("/{configId}/api-key")
    public Map<String, Object> setPullApiKey(@PathVariable String configId,
                                             @org.springframework.web.bind.annotation.RequestBody
                                             Map<String, Object> body) {
        require(configId);
        String value = body == null || body.get("key") == null
                ? "" : String.valueOf(body.get("key")).trim();
        String field = com.cosine.stock.infrastructure.storage.market.ExtSecretsStore
                .extApiKeyField(configId);
        if (value.isEmpty()) {
            secrets.clear(field);
        } else {
            // 会话 Cookie 当长期凭据：保存时就拒绝（让问题在配置阶段暴露）
            ExtDataStore.ExtConfigData config = store.get(configId).orElseThrow();
            String rejection = com.cosine.stock.app.market.executor.ExtPullService
                    .sessionCookieRejection(
                            extPullService.parsePull(config).auth()
                                    .getOrDefault("header", "Authorization"), value);
            if (rejection != null) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, rejection);
            }
            secrets.save(Map.of(field, value));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("key_set", !value.isEmpty());
        out.put("masked_key", com.cosine.stock.infrastructure.storage.market.ExtSecretsStore
                .mask(value));
        return out;
    }

    /** POST /{configId}/pull/test：请求外部 API 返回预览，不写入。 */
    @PostMapping("/{configId}/pull/test")
    public Map<String, Object> testPull(@PathVariable String configId) {
        ExtDataStore.ExtConfigData config = require(configId);
        try {
            return extPullService.testPull(config, extPullService.parsePull(config));
        } catch (com.alibaba.cola.exception.BizException e) {
            throw e;
        } catch (RuntimeException e) {
            // 上游 ValueError → HTTPException 400 同语义：拉取侧的形状/契约错误
            // 是 400 不是 500（GlobalExceptionHandler 只认 BizException）
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, e.getMessage());
        }
    }

    /** POST /{configId}/pull/run：手动触发一次拉取并写入（last_run 状态写回）。 */
    @PostMapping("/{configId}/pull/run")
    public Map<String, Object> runPull(@PathVariable String configId) {
        ExtDataStore.ExtConfigData config = require(configId);
        try {
            return extPullService.runPull(config, null);
        } catch (com.alibaba.cola.exception.BizException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, e.getMessage());
        }
    }

    /** POST /{configId}/backfill?start&end：按本地交易日逐日回补 timeseries 历史分区。 */
    @PostMapping("/{configId}/backfill")
    public Map<String, Object> backfill(@PathVariable String configId,
                                        @RequestParam String start,
                                        @RequestParam String end) {
        ExtDataStore.ExtConfigData config = require(configId);
        java.time.LocalDate startDay;
        java.time.LocalDate endDay;
        try {
            startDay = java.time.LocalDate.parse(start.trim());
            endDay = java.time.LocalDate.parse(end.trim());
        } catch (RuntimeException e) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE,
                    "日期格式错误 (应为 YYYY-MM-DD)");
        }
        try {
            return extPullService.backfill(config, extPullService.parsePull(config),
                    startDay, endDay);
        } catch (com.alibaba.cola.exception.BizException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, e.getMessage());
        }
    }

    @PostMapping("/{configId}/upload")
    public Map<String, Object> upload(@PathVariable String configId,
                                      @RequestParam(value = "file", required = false)
                                              org.springframework.web.multipart.MultipartFile file,
                                      @RequestParam(value = "snapshot_date", required = false)
                                              String snapshotDate) {
        require(configId);
        if (file == null || file.isEmpty()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "请选择 CSV 文件");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (java.io.IOException e) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "无法读取上传文件");
        }
        return fileExe.upload(configId, file.getOriginalFilename(), content, snapshotDate);
    }

    /**
     * POST /api/ext-data/detect-fields：上传 CSV 自动探测列名/类型与 symbol/code 候选列
     * （「新建扩展表」上传引导消费）。
     */
    @PostMapping("/detect-fields")
    public Map<String, Object> detectFields(
            @RequestParam(value = "file", required = false)
                    org.springframework.web.multipart.MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "请选择 CSV 文件");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (java.io.IOException e) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "无法读取上传文件");
        }
        return fileExe.detectFields(file.getOriginalFilename(), content);
    }

    /**
     * GET /api/ext-data/{id}/series：扩展列迷你图序列（时序表；intraday/daily 两粒度）。
     * 无分区 → items 空集（fail-closed，不回退其他窗口）。
     */
    @GetMapping("/{configId}/series")
    public Map<String, Object> series(
            @PathVariable String configId,
            @RequestParam String field,
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(required = false) String symbols,
            @RequestParam(defaultValue = "10") int days,
            @RequestParam(defaultValue = "auto") String granularity) {
        require(configId);
        return seriesExe.series(configId, field, date, csv(symbols), days, granularity);
    }

    /**
     * POST /api/ext-data/{id}/fix-symbol：把已有数据 symbol 列归一为 代码.交易所
     * （instruments 维表优先，兜底 6 开头 .SH / 其余 .SZ）；返回重写文件数。
     */
    @PostMapping("/{configId}/fix-symbol")
    public Map<String, Object> fixSymbol(@PathVariable String configId) {
        require(configId);
        return Map.of("status", "ok", "fixed_files", fileExe.fixSymbol(configId));
    }

    /** 逗号分隔 → 列表（空白丢弃）。 */
    private static List<String> csv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String item : raw.split(",")) {
            if (!item.isBlank()) {
                out.add(item.trim());
            }
        }
        return out;
    }

    /**
     * GET /api/ext-data/{id}/dimension-intraday：板块等权分时（撤 EXTDATA-501 半边）。
     * 成分股 × 当日分钟K聚合（ref 优先前一交易日日K收盘 → 首根分钟 close 兜底），
     * 全市场对照线并行输出；无分钟分区/无成分 → 诚实 no_data/empty 状态。
     */
    @GetMapping("/{configId}/dimension-intraday")
    public Map<String, Object> dimensionIntraday(
            @PathVariable String configId,
            @RequestParam String field,
            @RequestParam String value,
            @RequestParam(name = "date", required = false) String date) {
        require(configId);
        return dimensionIntradayExe.compute(configId, field, value, date);
    }

    // ── 辅助 ────────────────────────────────────────────────────────────

    private static String str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    /**
     * 归一化配置文档：{@code base} 为编辑时的既有文档（null = 新建）。
     * 校验字段名唯一 + mode 白名单，补 created_at / updated_at。
     */
    private Map<String, Object> normalizeConfig(String id, Map<String, Object> body,
                                                Map<String, Object> base) {
        Map<String, Object> config = base == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(base);
        config.put("id", id);

        String label = body != null && body.containsKey("label")
                ? str(body, "label") : String.valueOf(config.getOrDefault("label", ""));
        if (label.isBlank()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "表名不能为空");
        }
        String mode = body != null && body.containsKey("mode")
                ? str(body, "mode") : String.valueOf(config.getOrDefault("mode", "snapshot"));
        if (!"snapshot".equals(mode) && !"timeseries".equals(mode)) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "mode 只允许 snapshot 或 timeseries");
        }
        Object fields = body != null && body.containsKey("fields")
                ? body.get("fields") : config.get("fields");
        if (!(fields instanceof List<?> fieldList) || fieldList.isEmpty()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "至少需要一个字段");
        }
        List<String> names = new ArrayList<>();
        for (Object f : fieldList) {
            if (!(f instanceof Map<?, ?> m)) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "字段定义必须是对象");
            }
            String name = String.valueOf(m.get("name") == null ? "" : m.get("name")).trim();
            if (name.isEmpty()) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "字段名不能为空");
            }
            if (names.contains(name)) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "扩展数据字段名不能重复: " + name);
            }
            names.add(name);
        }

        config.put("label", label);
        config.put("mode", mode);
        config.put("fields", fields);
        for (String key : List.of("description", "symbol_map", "code_map", "market_level", "pull")) {
            if (body != null && body.containsKey(key)) {
                config.put(key, body.get(key));
            }
        }
        String now = nowIso();
        config.putIfAbsent("created_at", now);
        config.put("updated_at", now);
        return config;
    }

    /** 本地时区秒精度（与 CustomSignalTspController 同口径：前端裸字符串切片展示）。 */
    private static String nowIso() {
        return java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    }

    /** 配置声明的字段顺序；无 fields 时退化为 symbol（不造假列）。 */
    private static List<String> configuredFields(ExtDataStore.ExtConfigData config) {
        List<String> out = new ArrayList<>();
        var fields = config.raw().path("fields");
        if (fields.isArray()) {
            for (var f : fields) {
                String name = f.path("name").asText("");
                if (!name.isBlank()) {
                    out.add(name);
                }
            }
        }
        if (out.isEmpty()) {
            out.add("symbol");
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    /** 导出前剥掉 URL 上的凭据参数（上游 _clean_url 同口径的最小实现）。 */
    private static void sanitizeForExport(Map<String, Object> config) {
        Object pull = config.get("pull");
        if (!(pull instanceof Map<?, ?> p)) {
            return;
        }
        Object url = p.get("url");
        if (url instanceof String s && !s.isBlank()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mutable = (Map<String, Object>) p;
            mutable.put("url", stripCredentialQuery(s));
            // 运行时状态不入包
            for (String key : List.of("last_run", "last_status", "last_message", "last_rows", "next_run")) {
                mutable.remove(key);
            }
            mutable.put("enabled", false);
        }
    }

    /** 删掉 query 里看起来是凭据的参数（key/token/secret/password/sign/...）。 */
    private static String stripCredentialQuery(String url) {
        int q = url.indexOf('?');
        if (q < 0) {
            return url;
        }
        java.util.regex.Pattern cred = java.util.regex.Pattern.compile(
                "(?i)^(key|apikey|api_key|token|access_?token|refresh_?token|secret|client_?secret|"
                        + "password|passwd|authorization|cookie|sign|signature|sig|credential)$");
        String query = url.substring(q + 1);
        List<String> kept = new ArrayList<>();
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            if (!cred.matcher(name).matches()) {
                kept.add(pair);
            }
        }
        return kept.isEmpty() ? url.substring(0, q)
                : url.substring(0, q + 1) + String.join("&", kept);
    }

    private static void putZipEntry(java.util.zip.ZipOutputStream zip, String name, String content)
            throws java.io.IOException {
        zip.putNextEntry(new java.util.zip.ZipEntry(name));
        zip.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String toJson(Object value) {
        try {
            return VALUE_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "序列化失败");
        }
    }

    /**
     * 解析配置 ZIP：只允许 {@code manifest.json + ext_data/{id}/config.json} 两项，
     * 且包内 id 必须与路径一致（上游 {@code _read_config} 同口径）。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readConfigPackage(
            org.springframework.web.multipart.MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "请选择扩展配置 ZIP");
        }
        long max = 4L * 1024 * 1024;
        if (file.getSize() > max) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "请选择不超过 4 MiB 的扩展配置 ZIP");
        }
        try (var zip = new java.util.zip.ZipInputStream(file.getInputStream())) {
            java.util.zip.ZipEntry entry;
            Map<String, String> files = new LinkedHashMap<>();
            int entries = 0;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                if (++entries > 16) {
                    throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "扩展配置包条目过多，只允许清单和一张表的 config.json");
                }
                files.put(entry.getName(),
                        new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
            if (files.size() != 2 || !files.containsKey("manifest.json")) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "扩展配置包只允许清单和一张表的 config.json，不接收密钥或数据文件");
            }
            Object manifest = VALUE_MAPPER.readValue(files.get("manifest.json"), Object.class);
            if (!(manifest instanceof Map<?, ?> m)
                    || !"tsp-config-backup".equals(String.valueOf(m.get("format")))) {
                        throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "不支持的扩展配置包格式或版本");
            }
            String path = files.keySet().stream()
                    .filter(k -> !"manifest.json".equals(k)).findFirst().orElseThrow();
            var matcher = java.util.regex.Pattern
                    .compile("ext_data/([a-zA-Z0-9_]{1,64})/config\\.json").matcher(path);
            if (!matcher.matches()) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "扩展配置路径不合法");
            }
            Object parsed = VALUE_MAPPER.readValue(files.get(path), Object.class);
            if (!(parsed instanceof Map<?, ?> config)) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "config.json 不是对象");
            }
            Map<String, Object> out = new LinkedHashMap<>((Map<String, Object>) config);
            if (!matcher.group(1).equals(String.valueOf(out.get("id")))) {
                throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "扩展配置标识与包内路径不一致");
            }
            return out;
        } catch (java.io.IOException e) {
            throw new com.alibaba.cola.exception.BizException(BAD_SHAPE, "无法读取扩展配置包，请选择有效的 ZIP 文件");
        }
    }

    /** 无 name 列才补 instruments 真名（对齐上游 _with_instrument_name；查不到保持原值）。 */
    private void enrichNames(List<Map<String, Object>> rows) {
        List<String> symbols = rows.stream()
                .map(r -> String.valueOf(r.get("symbol")))
                .distinct()
                .toList();
        if (symbols.isEmpty()) {
            return;
        }
        Map<String, String> names = instruments.namesBySymbol(symbols);
        for (Map<String, Object> row : rows) {
            if (row.get("name") == null || String.valueOf(row.get("name")).isBlank()) {
                String sym = String.valueOf(row.get("symbol"));
                String name = names.get(sym);
                String label = (String) row.get("股票简称");
                row.put("name", name != null && !name.equals(sym) ? name
                        : (label == null || label.isBlank() ? sym : label));
            }
        }
    }
}
