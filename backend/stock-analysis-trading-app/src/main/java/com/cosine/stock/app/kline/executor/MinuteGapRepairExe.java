package com.cosine.stock.app.kline.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.market.executor.MinuteGapScanExe;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.market.InstrumentTable;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowMinuteNormalizer;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;

import java.time.Clock;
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
import org.springframework.stereotype.Component;

/**
 * 分钟缺口定向补拉（撤 KLINE-501 repair 半边）：按 (symbol, date) 分组批量
 * 回源 TickFlow 分钟K → Parquet 落盘 → 复查剩余缺口，任务化执行
 * （PipelineJobStore，前端 invalidate pipelineJobs 后走 /api/pipeline/jobs 轮询）。
 *
 * <p>对照上游 api/kline.py repair_minute_gaps + trigger_minute_sync(repair_*)：
 * 体形状校验（400 族）在 adapter 层；本类负责能力预检（403）、单飞行（409）、
 * 按日分组批量抓取（{@code sync_and_persist_minute(repair_date=day)} 对偶——
 * 同日多标的合一次 batch 调用）与复查计数（「新增 X 根分钟 K，复查 Y 条，
 * 仍有 Z 条缺口」语义）。源窗口外的历史缺口补不回来——复查结果如实呈现，
 * 不承诺补齐（上游同语义）。
 *
 * <p>legacy 形态（体只传 symbols）：按标的回补最近 {@link #RECENT_DAYS} 天
 * （上游 override_days=10 强制回溯同口径）。
 */
@Component
public class MinuteGapRepairExe {

    public static final String JOB_NAME = "minute-gap-repair";
    /** 体形状上限（上游 minute_gaps.MAX_GAP_ROWS 逐字）。 */
    public static final int MAX_GAP_ROWS = 2000;
    /** legacy 形态回补窗口（上游 override_days=10 同口径）。 */
    public static final int RECENT_DAYS = 10;
    /** 单日 A 股分钟K上限（4 小时 × 60；MinuteKlineQryExe 同值）。 */
    static final int MAX_MINUTES_PER_DAY = 240;

    private static final Logger log = LoggerFactory.getLogger(MinuteGapRepairExe.class);
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    private final TickFlowClient tickFlow;
    private final ParquetMinuteKlineRepository repository;
    private final ParquetMinuteKlineRepository etfRepository;
    private final AssetTypeResolver assetTypeResolver;
    private final MinuteGapScanExe gapScan;
    private final PipelineJobStore jobStore;
    private final UserSecretProvider userSecrets;
    private final UserContextResolver userContext;
    private final Clock clock;
    private final TickFlowMinuteNormalizer normalizer = new TickFlowMinuteNormalizer();

    public MinuteGapRepairExe(TickFlowClient tickFlow, ParquetMinuteKlineRepository repository,
                              @org.springframework.beans.factory.annotation.Qualifier("parquetEtfMinuteKlineRepository")
                              ParquetMinuteKlineRepository etfRepository,
                              AssetTypeResolver assetTypeResolver,
                              MinuteGapScanExe gapScan, PipelineJobStore jobStore,
                              UserSecretProvider userSecrets, UserContextResolver userContext,
                              Clock clock) {
        this.tickFlow = tickFlow;
        this.repository = repository;
        this.etfRepository = etfRepository;
        this.assetTypeResolver = assetTypeResolver;
        this.gapScan = gapScan;
        this.jobStore = jobStore;
        this.userSecrets = userSecrets;
        this.userContext = userContext;
        this.clock = clock;
    }

    /** 定向补拉（adapter 已完成体形状校验）：targets = 日期 → 标的组（去重后）。 */
    public Map<String, Object> startTargetedRepair(Map<LocalDate, List<String>> targets) {
        return start(targets);
    }

    /** legacy 补拉：按标的回补最近 RECENT_DAYS 天（含当日）。 */
    public Map<String, Object> startRecentRepair(List<String> symbols) {
        LocalDate today = LocalDate.now(clock.withZone(CN));
        Map<LocalDate, List<String>> targets = new LinkedHashMap<>();
        for (int i = RECENT_DAYS - 1; i >= 0; i--) {
            targets.put(today.minusDays(i), symbols);
        }
        return start(targets);
    }

    /** 能力预检（403）→ 单飞行（409）→ claim → 异步补拉 → {status, job_id}。 */
    private Map<String, Object> start(Map<LocalDate, List<String>> targets) {
        // 档位预检：none/free 档无 kline.minute.batch（分钟K为付费档能力），
        // 上游 _minute_allowed 403 同语义（repair 不做诚实空面——任务启动了却拉不到
        // 任何数据只会让用户白等）
        if (!tickFlow.hasCapability(TickFlowClient.CAP_KLINE_MINUTE_BATCH)) {
            throw new BizException("KLINE-403", "当前分钟数据源不可用, 请先在设置中配置可用数据源");
        }
        LocalDate today = LocalDate.now(clock.withZone(CN));
        if (jobStore.find(JOB_NAME, today)
                .filter(j -> PipelineJobStore.STATUS_RUNNING.equals(j.status())).isPresent()) {
            throw new BizException("KLINE-409", "已有数据任务正在运行, 请等待完成后再批量补拉");
        }
        String apiKey = resolveApiKey();   // 请求线程先固化（任务线程无用户上下文）
        if (!jobStore.claim(JOB_NAME, today, true)) {
            throw new BizException("KLINE-409", "已有数据任务正在运行, 请等待完成后再批量补拉");
        }
        Thread.ofVirtual().name("minute-gap-repair-" + today).start(() -> {
            try (PipelineJobStore.LeaseHeartbeat ignored = jobStore.startHeartbeat(
                    JOB_NAME, today, PipelineJobStore.DEFAULT_HEARTBEAT_INTERVAL)) {
                long started = System.currentTimeMillis();
                try {
                    int added = repair(apiKey, targets);
                    int remaining = countRemaining(targets);
                    jobStore.succeed(JOB_NAME, today, System.currentTimeMillis() - started);
                    log.info("minute gap repair done: {} dates, {} symbols, +{} rows, {} gaps remaining",
                            targets.size(), targets.values().stream().mapToInt(List::size).sum(),
                            added, remaining);
                } catch (Exception e) {
                    jobStore.fail(JOB_NAME, today, System.currentTimeMillis() - started,
                            SafeEcho.sanitize(e.toString()));
                }
            }
        });
        String jobId = jobStore.find(JOB_NAME, today)
                .map(j -> String.valueOf(j.id())).orElse(JOB_NAME);
        return Map.of("status", "started", "job_id", jobId);
    }

    /** 按日分组批量抓取（同日多标的合一次 batch 调用，客户端内部分块限速）；返回新增行数。
     * 资产分表路由（§三十六）：按解析资产面拆两组分别落 kline_minute / kline_etf_minute。 */
    private int repair(String apiKey, Map<LocalDate, List<String>> targets) {
        int added = 0;
        for (Map.Entry<LocalDate, List<String>> group : targets.entrySet()) {
            LocalDate date = group.getKey();
            List<String> thscodes = InstrumentTable.of(group.getValue()).thscodes().stream().toList();
            if (thscodes.isEmpty()) {
                continue;
            }
            long startMs = date.atStartOfDay(CN).toInstant().toEpochMilli();
            long endMs = date.plusDays(1).atStartOfDay(CN).toInstant().toEpochMilli() - 1;
            var raw = tickFlow.minuteBatch(apiKey, thscodes, MAX_MINUTES_PER_DAY, startMs, endMs);
            List<MinuteKlineRow> rows = normalizer.normalize(raw);
            // 分表落盘：etf 行 → kline_etf_minute，其余 → kline_minute（上游
            // asset_type 拆表同语义；指数无上游分钟面 → 落个股表亦无档，查询面
            // 落空即诚实缺目录）
            Map<Boolean, List<MinuteKlineRow>> byFace = new LinkedHashMap<>();
            for (MinuteKlineRow row : rows) {
                boolean etf = AssetTypeResolver.ETF.equals(
                        assetTypeResolver.resolve(row.symbol()));
                byFace.computeIfAbsent(etf, k -> new ArrayList<>()).add(row);
            }
            if (!byFace.getOrDefault(Boolean.TRUE, List.of()).isEmpty()) {
                added += etfRepository.upsert(byFace.get(Boolean.TRUE));
            }
            if (!byFace.getOrDefault(Boolean.FALSE, List.of()).isEmpty()) {
                added += repository.upsert(byFace.get(Boolean.FALSE));
            }
        }
        return added;
    }

    /** 复查剩余缺口（上游 count_remaining_gaps 对偶）：限定本次标的与日期再跑体检。 */
    private int countRemaining(Map<LocalDate, List<String>> targets) {
        Set<String> symbols = new LinkedHashSet<>();
        List<String> dates = new ArrayList<>();
        targets.forEach((date, group) -> {
            dates.add(date.toString());
            symbols.addAll(group);
        });
        MinuteGapScanExe.Report report = gapScan.scan(List.copyOf(symbols), dates, MAX_GAP_ROWS);
        return report.gaps().size();
    }

    /** 用户密钥 → env 兜底（MinuteKlineQryExe.apiKey 同链；无用户上下文走 env）。 */
    private String resolveApiKey() {
        try {
            var userKey = userSecrets.plainValue(userContext.currentUserId(), "tickflow");
            if (userKey.isPresent()) {
                return userKey.get();
            }
        } catch (RuntimeException ignored) {
            // 无用户上下文 → 环境变量
        }
        return System.getenv("TICKFLOW_API_KEY");
    }
}
