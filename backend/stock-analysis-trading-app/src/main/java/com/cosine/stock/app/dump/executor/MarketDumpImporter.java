package com.cosine.stock.app.dump.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.market.DumpBacklogPolicy;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.provider.fuyao.DumpDownloadService;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.market.MarketDumpParquetReader;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 全市场 dump 冷启动导入（票13）：
 * 落后策略选 dump（≤7 交易日 daily-k-10d 增量 / 超过则 daily-k 全量，{@link DumpBacklogPolicy}）
 * → 预签名即取即用下载（{@link DumpDownloadService}）→ 流式分批归一
 * → (symbol,date) keep-existing UPSERT 入 Parquet（本地更新的行不被旧 dump 覆盖）。
 * 可观测：进度/失败明细见 {@link DumpImportProgress}；续传标记见 {@link DumpProgressStore}。
 * API Key 走设置链：user_secrets(fuyao) → 环境变量 FUYAO_API_KEY。
 */
@Component
public class MarketDumpImporter {

    static final String PROVIDER_KEY = "fuyao";
    static final String ENV_KEY = "FUYAO_API_KEY";
    /** 分批入库大小：全量 dump ~945 万行的内存上界。 */
    static final int BATCH_SIZE = 20_000;

    private static final Logger log = LoggerFactory.getLogger(MarketDumpImporter.class);
    private static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    private final DumpDownloadService downloadService;
    private final ParquetKlineRepository repository;
    private final MarketDumpParquetReader dumpReader = new MarketDumpParquetReader();
    private final DataProperties dataProperties;
    private final UserSecretProvider userSecrets;
    private final UserContextResolver userContext;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "market-dump-importer");
        t.setDaemon(true);
        return t;
    });

    private final DumpImportProgress progress = new DumpImportProgress();

    public MarketDumpImporter(DumpDownloadService downloadService,
                              ParquetKlineRepository repository, DataProperties dataProperties,
                              UserSecretProvider userSecrets, UserContextResolver userContext) {
        this.downloadService = downloadService;
        this.repository = repository;
        this.dataProperties = dataProperties;
        this.userSecrets = userSecrets;
        this.userContext = userContext;
    }

    /** 触发一次导入（异步执行），返回进度快照；已有导入在跑时拒绝。 */
    public Map<String, Object> trigger() {
        if (progress.isRunning()) {
            throw new BizException("DUMP-001", "dump 导入已在进行中");
        }
        // API Key 与用户上下文须在请求线程解析（异步线程无 SecurityContext）
        String apiKey = resolveApiKey();
        LocalDate today = LocalDate.now(TRADE_ZONE);
        DumpBacklogPolicy.Plan plan = DumpBacklogPolicy.plan(repository.latestPartitionDate(), today);
        executor.submit(() -> run(plan, today, apiKey));
        return progress();
    }

    /** 进度快照（AC5）。 */
    public Map<String, Object> progress() {
        return progress.snapshot();
    }

    void run(DumpBacklogPolicy.Plan plan, LocalDate today, String apiKey) {
        String dumpType = plan.dumpType();
        String dumpKey = dumpType + "@" + today;
        progress.start(dumpType, dumpKey);
        DumpProgressStore store = new DumpProgressStore(dataProperties.getDir());
        try {
            if (store.completed(dumpKey)) {
                // 续传：当日该 dump 已完整导入过 → 跳过（幂等重跑）
                progress.succeedSkipped();
                log.info("dump import skipped (already completed): {}", dumpKey);
                return;
            }
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalStateException("未配置 fuyao API Key（user_secrets 或 FUYAO_API_KEY）");
            }
            Path dumpFile = Path.of(dataProperties.getDir(), "dump-cache", dumpType + ".parquet");
            progress.addRows(0);
            downloadService.download(apiKey, toDumpType(dumpType), dumpFile);
            log.info("dump downloaded: {} ({} bytes)", dumpFile, Files.size(dumpFile));

            List<KlineRow> batch = new ArrayList<>(BATCH_SIZE);
            dumpReader.forEach(dumpFile, row -> {
                batch.add(row);
                if (batch.size() >= BATCH_SIZE) {
                    repository.upsertKeepingExisting(List.copyOf(batch));
                    progress.addRows(batch.size());
                    batch.clear();
                }
            });
            if (!batch.isEmpty()) {
                repository.upsertKeepingExisting(List.copyOf(batch));
                progress.addRows(batch.size());
            }
            store.markCompleted(dumpKey);
            progress.succeed();
            log.info("dump import completed: {}, rows={}", dumpKey, progress.snapshot().get("rows_processed"));
        } catch (Exception e) {
            log.error("dump import failed: {}", dumpKey, e);
            progress.fail(dumpKey, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    static FuyaoClient.DumpType toDumpType(String dumpType) {
        for (FuyaoClient.DumpType t : FuyaoClient.DumpType.values()) {
            if (t.wire().equals(dumpType)) {
                return t;
            }
        }
        throw new IllegalArgumentException("unknown dump type: " + dumpType);
    }

    String resolveApiKey() {
        long userId = userContext.currentUserId();
        Optional<String> userKey = userSecrets.plainValue(userId, PROVIDER_KEY);
        return userKey.orElseGet(() -> System.getenv(ENV_KEY));
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
