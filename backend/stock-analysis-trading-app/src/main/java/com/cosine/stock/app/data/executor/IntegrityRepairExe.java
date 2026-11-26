package com.cosine.stock.app.data.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowDailyNormalizer;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 逐日精准回补（撤 INTEGRITY-501；上游 {@code repair_daily.repair_integrity_issues}
 * 的收窄对偶）。
 *
 * <p>修什么：只修 {@link IntegrityScanExe} 判为可修补的两类——<b>missing</b>
 * （该资产族当日无分区而其他族有，确定是交易日）与 <b>corrupt</b>（分区目录在但
 * 无 parquet 或全为 0 字节）。做法是<b>按日重取</b>：对 (资产族, 日期) 用 TickFlow
 * 日K窗口接口拉该族标的当日一根，归一后 upsert 落盘；corrupt 分区先清掉空文件。
 *
 * <p>修完立即复检并落新报告（上游 {@code run_check} 同口径）；仍有可修补项 →
 * 报告带 {@code repair_error} 且任务失败（前端可见原因），不谎报成功。
 *
 * <p>修补完成后按<b>被触摸标的</b>重算 enriched 依赖（M149，
 * {@link IntegrityEnrichedRecompute}）：选股/回测/自选/监控全都优先读 enriched
 * 分区，只补原始面会让报告变绿而分析面仍读修补前的陈旧行。重算失败如实进
 * {@code repair_error}（不谎报修好）。
 *
 * <p><b>边界</b>：上游还有 snapshot/invalid/unconfirmed 三类，本仓扫描面本身就不判
 * 这三类（{@link IntegrityScanExe} javadoc 已述），修复面与扫描面同宽。写入是 upsert
 * 合并（不清空既有行），故不建备份目录（上游 {@code integrity_backups} 用于
 * destructive 重写；本仓无破坏性写）。
 */
@Component
public class IntegrityRepairExe {

    private static final Logger log = LoggerFactory.getLogger(IntegrityRepairExe.class);
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    /** 资产族 → parquet 目录名（与 IntegrityScanExe 同映射）。 */
    private static final Map<String, String> ASSET_TABLES = Map.of(
            "stock", "kline_daily",
            "etf", "kline_etf_daily",
            "index", "kline_index_daily");
    static final String ENV_TICKFLOW_KEY = "TICKFLOW_API_KEY";
    private static final String PROVIDER_KEY = "tickflow";

    private final IntegrityScanExe scanExe;
    private final TickFlowClient tickFlow;
    private final ParquetKlineRepository stockRepo;
    private final ParquetKlineRepository etfRepo;
    private final ParquetKlineRepository indexRepo;
    private final ParquetInstrumentsRepository instruments;
    private final SystemDataSourceKeys systemKeys;
    private final TickFlowDailyNormalizer normalizer = new TickFlowDailyNormalizer();
    private final IntegrityEnrichedRecompute enrichedRecompute;
    private final Path dataDir;

    public IntegrityRepairExe(IntegrityScanExe scanExe,
                              TickFlowClient tickFlow,
                              @Qualifier("parquetKlineRepository") ParquetKlineRepository stockRepo,
                              @Qualifier("parquetEtfKlineRepository") ParquetKlineRepository etfRepo,
                              @Qualifier("parquetIndexKlineRepository") ParquetKlineRepository indexRepo,
                              ParquetInstrumentsRepository instruments,
                              SystemDataSourceKeys systemKeys,
                              IntegrityEnrichedRecompute enrichedRecompute,
                              DataProperties dataProperties) {
        this.scanExe = scanExe;
        this.tickFlow = tickFlow;
        this.stockRepo = stockRepo;
        this.etfRepo = etfRepo;
        this.indexRepo = indexRepo;
        this.instruments = instruments;
        this.systemKeys = systemKeys;
        this.enrichedRecompute = enrichedRecompute;
        this.dataDir = Path.of(dataProperties.getDir());
    }

    /**
     * 同步前置校验（上游 repair 端点在排任务前就抛 409/403/400）：
     * 报告 id 一致性、可修补项存在、日K能力在位。
     */
    public void validate(String reportId) {
        requireReport(reportId);
        if (!tickFlow.hasCapability(TickFlowClient.CAP_KLINE_DAILY_BATCH)) {
            throw new BizException("INTEGRITY-403", "当前日K数据源不可用, 请先检查数据源配置");
        }
    }

    /**
     * 按报告修补并复检。
     *
     * @param reportId 自检报告 id（必须与当前最新报告一致，否则 409）
     * @return 复检后的新报告（可能带 {@code repair_error}）
     */
    public Map<String, Object> repair(String reportId) {
        Map<String, Object> report = requireReport(reportId);
        int lookbackDays = intValue(report.get("lookback_days"), 30);
        List<String> assets = stringList(report.get("asset_types"), List.of("stock"));

        // 能力预检（上游 403：当前日K数据源不可用）
        if (!tickFlow.hasCapability(TickFlowClient.CAP_KLINE_DAILY_BATCH)) {
            throw new BizException("INTEGRITY-403", "当前日K数据源不可用, 请先检查数据源配置");
        }

        List<Map<String, Object>> issues = repairableIssues(report);
        String apiKey = resolveApiKey();
        int repairedDays = 0;
        List<String> failures = new ArrayList<>();
        Map<String, Set<String>> touched = new LinkedHashMap<>();
        for (Map<String, Object> issue : issues) {
            String asset = String.valueOf(issue.get("asset_type"));
            LocalDate day;
            try {
                day = LocalDate.parse(String.valueOf(issue.get("date")));
            } catch (RuntimeException e) {
                continue;
            }
            String table = ASSET_TABLES.get(asset);
            if (table == null) {
                continue;
            }
            try {
                if ("corrupt".equals(issue.get("kind"))) {
                    clearCorruptPartition(table, day);   // 先清掉空/损坏文件，避免 upsert 读坏文件
                }
                List<String> written = fetchDay(asset, day, apiKey);
                if (!written.isEmpty()) {
                    repairedDays++;
                    touched.computeIfAbsent(asset, k -> new LinkedHashSet<>()).addAll(written);
                } else {
                    failures.add(asset + " " + day + "：数据源未返回当日数据");
                }
            } catch (RuntimeException e) {
                failures.add(asset + " " + day + "：" + SafeEcho
                        .sanitize(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }

        // M149：原始面补完 → 依赖面重算（enriched）。失败如实并入 failures，
        // 避免「报告绿、分析面仍读陈旧行」的假修好。
        Map<String, Object> enriched = enrichedRecompute.run(touched);
        Object enrichedErrors = enriched.get("errors");
        if (enrichedErrors instanceof List<?> list) {
            for (Object item : list) {
                failures.add(String.valueOf(item));
            }
        }

        // 复检并落新报告（同 lookback/asset_types，与上游 run_check 复检同口径）
        Map<String, Object> after = scanExe.scan(lookbackDays, assets);
        after.put("enriched_sync", enriched);
        Object remaining = after.get("repairable_count");
        if (failures.isEmpty() && Integer.valueOf(0).equals(remaining)) {
            return after;
        }
        String message = failures.isEmpty()
                ? "修补后仍有 " + remaining + " 个问题, 请查看同步日志和数据源状态"
                : "修补未完全成功: " + String.join("；", failures);
        after.put("repair_error", message);
        scanExe.saveReport(after);   // 复检后再存一次带原因的报告（上游 _save 同口径）
        log.warn("integrity repair incomplete ({} days repaired): {}", repairedDays, message);
        return after;
    }

    /** 报告 id 校验（上游 409：自检报告已变化, 请重新自检后再修补）。 */
    private Map<String, Object> requireReport(String reportId) {
        Map<String, Object> report = scanExe.latestReport();
        if (report == null || !String.valueOf(report.get("id")).equals(reportId)) {
            throw new BizException("INTEGRITY-409", "自检报告已变化, 请重新自检后再修补");
        }
        if (repairableIssues(report).isEmpty()) {
            throw new BizException("INTEGRITY-002", "当前没有可自动修补的问题");
        }
        return report;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> repairableIssues(Map<String, Object> report) {
        Object raw = report.get("issues");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("repairable"))) {
                out.add((Map<String, Object>) map);
            }
        }
        return out;
    }

    /** 该族标的宇宙（instruments 类型过滤；目录缺失 → 空集，该日无标的可补）。 */
    private List<String> universe(String asset) {
        List<String> symbols = new ArrayList<>();
        for (Map.Entry<String, ParquetInstrumentsRepository.InstrumentRow> e
                : instruments.all().entrySet()) {
            String type = e.getValue().type() == null || e.getValue().type().isBlank()
                    ? "stock" : e.getValue().type().strip().toLowerCase();
            if (type.equals(asset)) {
                symbols.add(e.getKey());
            }
        }
        return symbols;
    }

    /** 按日重取该族日K → upsert；返回落盘行数（0 = 数据源无当日数据）。 */
    private List<String> fetchDay(String asset, LocalDate day, String apiKey) {
        List<String> symbols = universe(asset);
        if (symbols.isEmpty()) {
            throw new IllegalStateException("标的目录缺失，无法确定该族标的");
        }
        long startMs = day.atStartOfDay(CN).toInstant().toEpochMilli();
        long endMs = day.plusDays(1).atStartOfDay(CN).toInstant().toEpochMilli() - 1;
        var raw = tickFlow.dailyBatch(apiKey, symbols, 1, startMs, endMs);
        List<KlineRow> rows = normalizer.normalize(raw);
        if (rows.isEmpty()) {
            return List.of();
        }
        repository(asset).upsert(rows);
        // 返回实际写入的标的（M149：enriched 重算的输入面；上游 batch 后同源）
        return rows.stream().map(KlineRow::symbol).distinct().toList();
    }

    private ParquetKlineRepository repository(String asset) {
        return switch (asset) {
            case "etf" -> etfRepo;
            case "index" -> indexRepo;
            default -> stockRepo;
        };
    }

    /** 清掉 corrupt 分区里的空/损坏 parquet（只删 0 字节或目录内无 parquet 的情形）。 */
    private void clearCorruptPartition(String table, LocalDate day) {
        Path dir = dataDir.resolve(table).resolve("date=" + day);
        if (!Files.isDirectory(dir)) {
            return;
        }
        boolean allEmpty = true;
        try (var stream = Files.list(dir)) {
            List<Path> files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".parquet")).toList();
            if (files.isEmpty()) {
                return;
            }
            for (Path file : files) {
                if (Files.size(file) > 0) {
                    allEmpty = false;
                    break;
                }
            }
        } catch (IOException e) {
            return;
        }
        if (!allEmpty) {
            return;   // 有真实数据 → 不动（upsert 合并即可）
        }
        try (var stream = Files.list(dir)) {
            for (Path file : stream.toList()) {
                if (Files.isRegularFile(file) && Files.size(file) == 0) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException e) {
            log.info("integrity repair: clear corrupt partition failed ({} {}): {}", table, day,
                    SafeEcho.sanitize(e.toString()));
        }
    }

    private String resolveApiKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(ENV_TICKFLOW_KEY),
                () -> systemKeys.plainValue(PROVIDER_KEY));
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    private static List<String> stringList(Object value, List<String> fallback) {
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return fallback;
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            out.add(String.valueOf(item));
        }
        return out;
    }
}
