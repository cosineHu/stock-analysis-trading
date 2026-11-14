package com.cosine.stock.app.ai.executor;

import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * AI 报告的 JSON 存储（TSP {@code app/services/json_report_store.py} 对偶）。
 *
 * <p>上游把财务分析 / 个股分析 / 大盘复盘三类报告做成「近乎逐字的三份拷贝，只差
 * 文件名、上限、id 前缀」，后来抽成一个共享底座 + 三次实例化。这里照同一结构：
 * 一个类 + {@link Kind} 枚举固化差异。
 *
 * <p><b>上游文件名（实测，与本仓原实现不一致）</b>：
 * <ul>
 *   <li>财务分析 → {@code ai_reports.json}（本仓此前写 {@code ai_financial_reports.json}
 *       ——错的，已纠正；否则读/写落在两个文件上，列表永远看不到刚保存的报告）</li>
 *   <li>个股分析 → {@code ai_stock_reports.json}</li>
 *   <li>大盘复盘 → {@code ai_market_recaps.json}</li>
 * </ul>
 *
 * <p><b>不变量</b>：数组按 {@code created_at} 降序、裁剪到上限（超限丢最旧）、
 * 临时文件 + 原子替换（进程中断不会留半截 JSON）、读改写加锁（请求线程与调度线程可能并发）。
 */
@Component
public class AiReportStore {

    /** 三类报告：文件名 / 上限 / id 前缀 / id 是否带 symbol。 */
    public enum Kind {
        FINANCIAL("ai_reports.json", 20, "rpt", true),
        STOCK("ai_stock_reports.json", 50, "sar", true),
        MARKET_RECAP("ai_market_recaps.json", 20, "mkr", false);

        final String filename;
        final int maxReports;
        final String idPrefix;
        final boolean idWithSymbol;

        Kind(String filename, int maxReports, String idPrefix, boolean idWithSymbol) {
            this.filename = filename;
            this.maxReports = maxReports;
            this.idPrefix = idPrefix;
            this.idWithSymbol = idWithSymbol;
        }
    }

    private static final Object LOCK = new Object();

    private final Path userDataDir;

    public AiReportStore(DataProperties dataProperties) {
        this.userDataDir = Paths.get(dataProperties.getDir(), "user_data");
    }

    /** 全部报告，{@code created_at} 降序；文件缺失/损坏 → 空表（不抛）。 */
    public List<Map<String, Object>> list(Kind kind) {
        Path file = userDataDir.resolve(kind.filename);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            var mapper = new ObjectMapper();
            var node = mapper.readTree(Files.readString(file));
            var arr = node.isArray() ? node : node.path("reports");
            if (!arr.isArray()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (var item : arr) {
                @SuppressWarnings("unchecked")
                Map<String, Object> row = mapper.convertValue(item, Map.class);
                out.add(row);
            }
            out.sort((a, b) -> String.valueOf(b.getOrDefault("created_at", ""))
                    .compareTo(String.valueOf(a.getOrDefault("created_at", ""))));
            return out;
        } catch (IOException e) {
            return List.of();
        }
    }

    /** 新增一条：补 id / created_at，裁剪到上限，原子写回。返回保存后的报告。 */
    public Map<String, Object> save(Kind kind, Map<String, Object> report) {
        synchronized (LOCK) {
            List<Map<String, Object>> reports = new ArrayList<>(list(kind));
            Map<String, Object> row = new LinkedHashMap<>(report);
            Object id = row.get("id");
            if (id == null || String.valueOf(id).isBlank()) {
                row.put("id", makeId(kind, row));
            }
            Object createdAt = row.get("created_at");
            if (createdAt == null || String.valueOf(createdAt).isBlank()) {
                row.put("created_at", nowIso());
            }
            reports.add(row);
            reports.sort((a, b) -> String.valueOf(b.getOrDefault("created_at", ""))
                    .compareTo(String.valueOf(a.getOrDefault("created_at", ""))));
            if (reports.size() > kind.maxReports) {
                reports = new ArrayList<>(reports.subList(0, kind.maxReports));
            }
            atomicWrite(kind, reports);
            return row;
        }
    }

    /** 删除一条；返回是否真的删了。 */
    public boolean delete(Kind kind, String reportId) {
        synchronized (LOCK) {
            List<Map<String, Object>> reports = new ArrayList<>(list(kind));
            int before = reports.size();
            reports.removeIf(r -> reportId != null && reportId.equals(String.valueOf(r.get("id"))));
            if (reports.size() == before) {
                return false;
            }
            atomicWrite(kind, reports);
            return true;
        }
    }

    /** 清空；返回删除条数。 */
    public int clear(Kind kind) {
        synchronized (LOCK) {
            int count = list(kind).size();
            atomicWrite(kind, List.of());
            return count;
        }
    }

    private static String makeId(Kind kind, Map<String, Object> report) {
        // 毫秒时间戳 + 短随机后缀：同毫秒内连续 save 的 id 不得碰撞（碰撞会让
        // 按 id 删除的 removeIf 误删同毫秒全部条目——CI 实测 flake）
        String base = kind.idPrefix + "_" + System.currentTimeMillis()
                + "_" + UUID.randomUUID().toString().substring(0, 8);
        if (!kind.idWithSymbol) {
            return base;
        }
        Object symbol = report.get("symbol");
        return base + "_" + (symbol == null ? "x" : symbol);
    }

    private void atomicWrite(Kind kind, List<Map<String, Object>> reports) {
        Path file = userDataDir.resolve(kind.filename);
        try {
            Files.createDirectories(userDataDir);
            var mapper = new ObjectMapper();
            String text = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(reports);
            Path tmp = file.resolveSibling(kind.filename + ".tmp");
            Files.writeString(tmp, text);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("AI 报告写入失败: " + kind.filename, e);
        }
    }

    /** 本地时区秒精度（与信号/扩展表同口径：界面直接展示）。 */
    private static String nowIso() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    }
}
