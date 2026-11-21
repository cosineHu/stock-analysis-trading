package com.cosine.stock.app.valuation;

import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.MarketSessions;

import com.cosine.stock.domain.market.ValuationSnapshot;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoValuationNormalizer;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.valuation.ValuationSnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 估值缓存按需刷新（票 M2-08）：fuyao valuations 批量拉取（单次 100 只上限，
 * 批间限速间隔）→ 本地 valuation_snapshots 覆盖落库。
 *
 * <p><b>不阻塞选股主路径</b>：选股侧估值条件命中且缓存陈旧时走
 * {@link #refreshAsync}（单飞防抖，失败仅记日志）——运行本身用当前缓存降级
 * 完成；显式刷新走管理员端点（sync，POST /api/data/valuations/refresh）。
 *
 * <p>密钥边界（票18 §9.7-C）：估值缓存全局共享，只走 SYSTEM 链
 * （env → sys_data_source_pool），<b>绝不读取用户密钥</b>。
 */
@Component
public class ValuationRefreshExe {

    static final String ENV_FUYAO_KEY = "FUYAO_API_KEY";

    /** fuyao 服务端单批上限（超出 code=1003 调用方错误），切分由本类负责。 */
    static final int BATCH_SIZE = 100;

    private static final Logger log = LoggerFactory.getLogger(ValuationRefreshExe.class);

    private final FuyaoClient fuyao;
    private final ValuationSnapshotRepository repository;
    private final SystemDataSourceKeys systemKeys;
    private final ParquetEnrichedRepository enrichedRepository;
    private final FuyaoValuationNormalizer normalizer = new FuyaoValuationNormalizer();
    private final long batchIntervalMs;
    private final AtomicBoolean inflight = new AtomicBoolean(false);

    public ValuationRefreshExe(FuyaoClient fuyao,
                               ValuationSnapshotRepository repository,
                               SystemDataSourceKeys systemKeys,
                               ParquetEnrichedRepository enrichedRepository,
                               @Value("${app.valuation.batch-interval-ms:1000}") long batchIntervalMs) {
        this.fuyao = fuyao;
        this.repository = repository;
        this.systemKeys = systemKeys;
        this.enrichedRepository = enrichedRepository;
        this.batchIntervalMs = batchIntervalMs;
    }

    /** 刷新结果汇总：batches = 本轮<b>已尝试</b>批数（含失败批，与 rows 对账：
     * rows < batches × 100 即存在失败批）；notReady = 上游 3002 未就绪（非错误）；
     * 完全失败（网络/凭证）以 rows=0 + 日志呈现，无独立 failed 信号（M3 增强）。 */
    public record RefreshResult(int batches, int rows, boolean notReady) {
    }

    /** 同步刷新（管理员端点/测试入口）：批间 sleep 限速，单批失败中止本轮。
     * trade_date 打戳 = <b>取数日（今天）</b>——fuyao 返回的是最新口径，调用方
     * 的历史 as_of 一律不进入落库时间戳（防伪造历史观测污染全局分位序列）。 */
    public RefreshResult refresh(Collection<String> thscodes) {
        List<String> codes = normalize(thscodes);
        // M60（M52 同款口径）：观测落库日期北京时间口径（防伪造历史观测同文件纪律）
        LocalDate tradeDate = MarketSessions.cnToday();
        int rows = 0;
        int attempted = 0;
        boolean notReady = false;
        for (int i = 0; i < codes.size(); i += BATCH_SIZE) {
            if (i > 0) {
                sleepBetweenBatches();
            }
            attempted++;
            List<String> batch = codes.subList(i, Math.min(i + BATCH_SIZE, codes.size()));
            try {
                var data = fuyao.valuationsSnapshot(fuyaoKey(), batch);
                if (data.isEmpty()) {
                    // 3002：当日估值未就绪——停批不报错、不落任何行（不造数据）
                    notReady = true;
                    break;
                }
                List<ValuationSnapshot> normalized = normalizer.normalize(data.get());
                repository.upsertBatch(normalized, tradeDate);
                rows += normalized.size();
            } catch (RuntimeException e) {
                // 单批失败中止本轮（限流/凭证/网络）：已落批次保留，下轮按需续拉
                log.warn("valuation refresh aborted at batch {}: {}", attempted, e.getMessage());
                return new RefreshResult(attempted, rows, notReady);
            }
        }
        return new RefreshResult(attempted, rows, notReady);
    }

    /**
     * 全市场刷新（管理员端点入口）：universe = enriched 最新分区的全部标的
     * （冷启动无分区 → 空宇宙 0 批，返回 0 行不报错）。全市场约 50 批 × 批间隔，
     * 端点耗时分钟级（前端/反代需相应超时）。
     */
    public RefreshResult refreshUniverse() {
        LocalDate universeDay = enrichedRepository.latestPartitionDate();
        List<String> symbols = universeDay == null ? List.of()
                : enrichedRepository.readPartitionAll(universeDay).stream()
                        .map(EnrichedRow::symbol).toList();
        return refresh(symbols);
    }

    /**
     * 异步单飞刷新（选股路径专用）：已在刷新中则本次跳过（防抖）；线程内异常
     * 全量吞掉只记日志——调用方不等待、不感知失败。
     */
    public void refreshAsync(Collection<String> thscodes) {
        if (!inflight.compareAndSet(false, true)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                refresh(thscodes);
            } catch (RuntimeException e) {
                log.warn("async valuation refresh failed: {}", e.getMessage());
            } finally {
                inflight.set(false);
            }
        }, "valuation-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    /** SYSTEM 链（票18）：env 优先 → 凭证池兜底；无用户密钥层。 */
    String fuyaoKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(ENV_FUYAO_KEY),
                () -> systemKeys.plainValue("fuyao"));
    }

    private List<String> normalize(Collection<String> thscodes) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String raw : thscodes) {
            try {
                out.add(Thscode.normalize(raw));
            } catch (IllegalArgumentException ignored) {
                // 非法代码不入批（不中断整轮）
            }
        }
        return new ArrayList<>(out);
    }

    private void sleepBetweenBatches() {
        if (batchIntervalMs <= 0) {
            return;
        }
        try {
            Thread.sleep(batchIntervalMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("valuation refresh interrupted", e);
        }
    }
}
