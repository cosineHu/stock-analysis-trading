package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 内置预设（概念/行业）手动拉取——移植 upstream app/services/ext_presets.py。
 *
 * <p>流程：config.json 的 pull.url（上游作者数据服务）GET → JSON 行数组（兼容
 * data/list/rows/result/results 信封解包）→ 结构转换（concepts[] 分号拼接为
 * 「所属概念」/ industries[] 横杠拼接为「所属同花顺行业」）→ part.parquet 覆盖写。
 * 只做手动触发（出厂 enabled=false，无定时任务）；0 行 = 失败不写。
 */
@Component
public class ExtPresetFetchExe {

    /** 概念/行业两预设的拉取定义（id → [维度字段名, 拼接符, 默认 URL]）。 */
    private static final Map<String, PresetSpec> PRESETS = Map.of(
            "ext_gn_ths", new PresetSpec("所属概念", ";", "concepts",
                    "https://shy313.com/api/plugins/market_flow/exports/ths-concepts"),
            "ext_hy_ths", new PresetSpec("所属同花顺行业", "-", "industries",
                    "https://shy313.com/api/plugins/market_flow/exports/ths-industries"));

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String[] ENVELOPE_KEYS = {"data", "list", "rows", "result", "results"};

    private final ExtDataStore store;

    public ExtPresetFetchExe(ExtDataStore store) {
        this.store = store;
    }

    private record PresetSpec(String dimensionField, String joiner, String arrayKey, String defaultUrl) {}

    /** 是否已知预设（未知 → 调用方 404）。 */
    public boolean isPreset(String configId) {
        return PRESETS.containsKey(configId);
    }

    /**
     * 拉取 + 转换 + 落盘。返回写入行数；非预设/0 行/网络失败抛 IllegalStateException
     * （调用方转 4xx，错误文案透出）。
     */
    public int fetch(String configId) {
        PresetSpec spec = PRESETS.get(configId);
        if (spec == null) {
            throw new IllegalStateException("未知的内置预设: " + configId);
        }
        String url = store.get(configId)
                .map(ExtDataStore.ExtConfigData::pullUrl)
                .filter(u -> !u.isBlank())
                .orElse(spec.defaultUrl());

        List<Map<String, Object>> raw = fetchJson(url);
        List<Map<String, Object>> rows = flatten(raw, spec);
        if (rows.isEmpty()) {
            throw new IllegalStateException("接口返回 0 行: " + url);
        }
        List<String> fieldOrder = List.of("symbol", "code", "股票代码", "股票简称", spec.dimensionField());
        return store.writeSnapshotRows(configId, fieldOrder, rows);
    }

    /** 接口结构 → 本地 schema（上游 _flatten_concept/_flatten_industry_rows 同构）。 */
    private List<Map<String, Object>> flatten(List<Map<String, Object>> raw, PresetSpec spec) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : raw) {
            String sym = str(r.get("symbol")).trim();
            if (sym.isEmpty()) {
                continue;
            }
            Object arr = r.get(spec.arrayKey());
            List<String> labels = new ArrayList<>();
            if (arr instanceof List<?> list) {
                for (Object item : list) {
                    String label = dimensionLabel(item);
                    if (!label.isEmpty()) {
                        labels.add(label);
                    }
                }
            } else if (arr instanceof JsonNode n && n.isArray()) {
                for (JsonNode item : n) {
                    String label = dimensionLabel(item);
                    if (!label.isEmpty()) {
                        labels.add(label);
                    }
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("股票代码", sym);
            row.put("股票简称", str(r.get("name")));
            row.put(spec.dimensionField(), String.join(spec.joiner(), labels));
            row.put("symbol", sym);
            row.put("code", sym.contains(".") ? sym.substring(0, sym.indexOf('.')) : sym);
            out.add(row);
        }
        return out;
    }

    /** GET JSON + 信封解包（30s 超时；非数组 = 失败）。 */
    private List<Map<String, Object>> fetchJson(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("Accept", "application/json")
                    .header("User-Agent", "stock-analysis-trading-ext-preset")
                    .GET()
                    .build();
            HttpResponse<String> resp = HttpClient.newHttpClient()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + url);
            }
            JsonNode node = JSON.readTree(resp.body());
            JsonNode list = findArray(node);
            if (list == null) {
                throw new IllegalStateException("接口返回不是数组，响应预览: "
                        + resp.body().substring(0, Math.min(200, resp.body().length())));
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode item : list) {
                Map<String, Object> row = new LinkedHashMap<>();
                item.properties().forEach(e -> {
                    JsonNode v = e.getValue();
                    // 文本取原值；数组/对象保留 JsonNode（flatten 侧识别）；其余 toString
                    if (v.isNull()) {
                        row.put(e.getKey(), null);
                    } else if (v.isTextual() || v.isNumber() || v.isBoolean()) {
                        row.put(e.getKey(), v.asText());
                    } else {
                        row.put(e.getKey(), v);
                    }
                });
                out.add(row);
            }
            return out;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("拉取失败: " + e.getMessage(), e);
        }
    }

    /** 信封解包：根数组原样；否则取常见键第一个数组；再退化为任意值第一个数组。 */
    private JsonNode findArray(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isArray()) {
            return node;
        }
        if (node.isObject()) {
            for (String key : ENVELOPE_KEYS) {
                JsonNode inner = node.get(key);
                if (inner != null && inner.isArray()) {
                    return inner;
                }
            }
            for (var v : node) {
                if (v.isArray()) {
                    return v;
                }
            }
        }
        return null;
    }

    private static String dimensionLabel(Object value) {
        if (value == null) {
            return "";
        }
        String text = value instanceof JsonNode n
                ? (n.isNull() ? "" : n.asText())
                : String.valueOf(value);
        text = text.trim();
        String lower = text.toLowerCase();
        if (lower.isEmpty() || lower.equals("nan") || lower.equals("none") || lower.equals("null")) {
            return "";
        }
        return text;
    }

    private static String str(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof JsonNode n) {
            return n.isNull() ? "" : n.asText();
        }
        return String.valueOf(value);
    }
}
