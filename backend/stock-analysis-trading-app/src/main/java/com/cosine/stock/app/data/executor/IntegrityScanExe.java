package com.cosine.stock.app.data.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 日K 完整性自检（上游 services/integrity_check.py 的<b>收窄口径</b>真做）。
 *
 * <p>上游 20 字段报告里有五种问题类型（missing/snapshot/corrupt/invalid/
 * unconfirmed），其中 snapshot（盘中未定版）与 invalid（数值异常）依赖
 * daily_health 状态与逐行数值校验面，本仓未建。本扫描真做三种：
 *
 * <ul>
 *   <li><b>missing（日期缺失）</b>：窗口内某交易日，至少一个资产族有分区而
 *       被扫描资产族没有——这是可确定的缺失（repairable）。</li>
 *   <li><b>corrupt（文件损坏或为空）</b>：分区目录在但无 parquet 文件或文件为空。</li>
 *   <li><b>空窗（非问题）</b>：全部资产族都无分区的日期视为非交易日（节假日）
 *       跳过——没有日历面时这是「不误报节假日」的唯一诚实口径。</li>
 * </ul>
 *
 * <p>报告落 {@code user_data/integrity_report.json}（原子 temp+move，与上游同
 * 路径同 version:1 形状），GET /api/data/integrity 读它。修复面（逐日精准回补
 * + 备份 + 依赖重算）本仓未建，repair 端点如实拒绝。
 */
@Component
public class IntegrityScanExe {

    private static final Logger log = LoggerFactory.getLogger(IntegrityScanExe.class);
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    /** 资产族 → parquet 目录名（上游 ASSET_TABLES 同映射）。 */
    private static final Map<String, String> ASSET_TABLES = Map.of(
            "stock", "kline_daily",
            "etf", "kline_etf_daily",
            "index", "kline_index_daily");
    private static final Map<String, String> ASSET_LABELS = Map.of(
            "stock", "股票", "etf", "ETF", "index", "指数");
    private static final Map<String, String> KIND_LABELS = Map.of(
            "missing", "日期缺失", "corrupt", "文件损坏或为空");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path dataDir;

    public IntegrityScanExe(DataProperties dataProperties) {
        this.dataDir = Path.of(dataProperties.getDir());
    }

    /** 报告文件路径（GET /integrity 与扫描共用）。 */
    public Path reportPath() {
        return dataDir.resolve("user_data").resolve("integrity_report.json");
    }

    /**
     * 复写报告（repair 复检后追加 {@code repair_error} 用；与 {@link #save} 同一
     * 原子 temp+move 口径）。上游 {@code run_repair} 在 run_check 之后 {@code _save}
     * 带错误原因的报告是同一步。
     */
    public void saveReport(Map<String, Object> report) {
        save(report);
    }

    /** GET /integrity 的 report 段：无报告/坏值 → null（前端显示「未自检」）。 */
    public Map<String, Object> latestReport() {
        Path path = reportPath();
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            Map<String, Object> value = JSON.readValue(Files.readString(path),
                    new TypeReference<Map<String, Object>>() { });
            return Integer.valueOf(1).equals(value.get("version")) ? value : null;
        } catch (Exception e) {
            log.info("integrity report unreadable, treated as none: {}",
                    SafeEcho.sanitize(e.toString()));
            return null;
        }
    }

    /**
     * 执行自检并落报告。返回报告（job 结果与 GET 共用形状）。
     *
     * @param lookbackDays 检查窗口天数（1–366）
     * @param assetTypes   资产族子集（stock/etf/index，非空）
     */
    public Map<String, Object> scan(int lookbackDays, List<String> assetTypes) {
        if (lookbackDays < 1 || lookbackDays > 366) {
            throw new BizException("INTEGRITY-002", "请选择 1～366 天的检查范围");
        }
        List<String> assets = assetTypes == null ? List.of() :
                assetTypes.stream().distinct().toList();
        if (assets.isEmpty() || !ASSET_TABLES.keySet().containsAll(assets)) {
            throw new BizException("INTEGRITY-002",
                    "asset_types 须为 stock/etf/index 的非空子集");
        }
        LocalDate end = LocalDate.now(CN).minusDays(1);
        LocalDate start = end.minusDays(lookbackDays - 1L);

        // 各资产族窗口内已有的分区日期
        Map<String, Set<LocalDate>> present = new LinkedHashMap<>();
        for (String asset : assets) {
            present.put(asset, partitionDates(ASSET_TABLES.get(asset), start, end));
        }
        // 参照集：任一被扫描族有分区的日期 = 确定是交易日
        Set<LocalDate> knownTradingDays = new HashSet<>();
        present.values().forEach(knownTradingDays::addAll);

        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> noDataAssets = new ArrayList<>();
        for (String asset : assets) {
            Set<LocalDate> days = present.get(asset);
            if (days.isEmpty()) {
                noDataAssets.add(asset);      // 窗口内完全无分区（与上游 no_data_assets 同语义）
                continue;
            }
            for (LocalDate day : knownTradingDays) {
                if (days.contains(day)) {
                    Path dir = dataDir.resolve(ASSET_TABLES.get(asset))
                            .resolve("date=" + day);
                    if (isCorrupt(dir)) {
                        rows.add(issue(asset, day, "corrupt", true, "分区存在但 parquet 文件缺失或为空"));
                    }
                } else {
                    rows.add(issue(asset, day, "missing", true, "其他资产族当日有分区，此资产族缺失"));
                }
            }
        }
        int repairable = 0;
        for (Map<String, Object> row : rows) {
            if (Boolean.TRUE.equals(row.get("repairable"))) {
                repairable++;
            }
        }
        String status = !rows.isEmpty() ? "issues"
                : noDataAssets.size() == assets.size() ? "empty" : "clean";

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("version", 1);
        report.put("id", UUID.randomUUID().toString().replace("-", ""));
        report.put("checked_at", Instant.now().toString());
        report.put("start_date", start.toString());
        report.put("end_date", end.toString());
        report.put("lookback_days", lookbackDays);
        report.put("asset_types", assets);
        report.put("status", status);
        report.put("repairable_count", repairable);
        report.put("uncertain_count", 0);
        report.put("no_data_assets", noDataAssets);
        report.put("issues", rows);
        save(report);
        return report;
    }

    /** 窗口内已有分区日期（date=YYYY-MM-DD 目录名，越界忽略）。 */
    private Set<LocalDate> partitionDates(String table, LocalDate start, LocalDate end) {
        Set<LocalDate> out = new HashSet<>();
        Path dir = dataDir.resolve(table);
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (var stream = Files.list(dir)) {
            stream.filter(Files::isDirectory).forEach(p -> {
                String name = p.getFileName().toString();
                if (!name.startsWith("date=")) {
                    return;
                }
                try {
                    LocalDate day = LocalDate.parse(name.substring("date=".length()));
                    if (!day.isBefore(start) && !day.isAfter(end)) {
                        out.add(day);
                    }
                } catch (Exception ignore) {
                    // 非法目录名不计入（也不报 corrupt——那是被扫描族窗口内的事）
                }
            });
        } catch (IOException e) {
            log.info("partition listing failed for {}: {}", table,
                    SafeEcho.sanitize(e.toString()));
        }
        return out;
    }

    /** corrupt 判定：目录存在但无 .parquet 文件，或全部文件大小为 0。 */
    private static boolean isCorrupt(Path partitionDir) {
        if (!Files.isDirectory(partitionDir)) {
            return false;    // 目录都不在 = missing，不是 corrupt
        }
        try (var stream = Files.list(partitionDir)) {
            List<Path> files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".parquet"))
                    .toList();
            if (files.isEmpty()) {
                return true;
            }
            return files.stream().allMatch(p -> {
                try {
                    return Files.size(p) == 0;
                } catch (IOException e) {
                    return true;
                }
            });
        } catch (IOException e) {
            return true;
        }
    }

    private static Map<String, Object> issue(String asset, LocalDate day, String kind,
                                             boolean repairable, String reason) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("asset_type", asset);
        row.put("asset_label", ASSET_LABELS.get(asset));
        row.put("date", day.toString());
        row.put("kind", kind);
        row.put("kind_label", KIND_LABELS.get(kind));
        row.put("reason", reason);
        row.put("repairable", repairable);
        row.put("symbols", List.of());
        row.put("symbol_count", 0);
        return row;
    }

    /** 报告原子落盘（temp + move，与上游 atomic_write_text 同语义）。 */
    private void save(Map<String, Object> report) {
        Path path = reportPath();
        try {
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(tmp, JSON.writeValueAsString(report));
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new BizException("INTEGRITY-500", "自检报告写入失败: " + e.getMessage());
        }
    }
}
