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
 * 扩展数据端点（概念/行业分析页数据面，dashboard-settings 后续——对照上游
 * app/api/ext_data.py 移植）：GET /api/ext-data（配置列表+同步日期）、
 * POST /api/ext-data/presets/{id}/fetch（手动拉取，「获取数据」按钮）、
 * GET /api/ext-data/{id}/rows（明细+instruments 真名 enrich）、
 * GET /api/ext-data/{id}/dimension-members（维度成员成分股）。
 * timeseries 模式表暂无本地消费（两预设均 snapshot），rows 按快照读。
 */
@RestController
@RequestMapping("/api/ext-data")
public class ExtDataTspController {

    /** 成员匹配分隔类（上游 _DIMENSION_SEPARATOR_CLASS，含 "-" 行业层级）。 */
    private static final Pattern SEP_BOUNDARY = Pattern.compile("(^|[、,，;；|/\\s-])%s($|[、,，;；|/\\s-])");

    private final ExtDataStore store;
    private final ExtPresetFetchExe presetFetch;
    private final ParquetInstrumentsRepository instruments;

    public ExtDataTspController(ExtDataStore store, ExtPresetFetchExe presetFetch,
                                ParquetInstrumentsRepository instruments) {
        this.store = store;
        this.presetFetch = presetFetch;
        this.instruments = instruments;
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
            item.put("latest_sync_date", store.latestSyncDate(c.id()));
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
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "拉取失败: " + e.getMessage());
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
        List<Map<String, Object>> all = store.readSnapshotRows(configId);
        enrichNames(all);
        String activeDate = store.latestSyncDate(configId);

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
        require(configId);
        String normalized = value == null ? "" : value.trim();
        if (field == null || field.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "字段不能为空");
        }
        if (normalized.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "标签值不能为空");
        }
        Pattern pattern = Pattern.compile(
                "(^|[、,，;；|/\\s-])" + Pattern.quote(normalized) + "($|[、,，;；|/\\s-])");

        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> row : store.readSnapshotRows(configId)) {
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
        body.put("date", store.latestSyncDate(configId));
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
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "url is required");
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
