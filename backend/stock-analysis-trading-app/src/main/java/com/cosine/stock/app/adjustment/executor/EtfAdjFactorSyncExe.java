package com.cosine.stock.app.adjustment.executor;

import java.util.ArrayList;
import java.util.List;

import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.market.adjustment.AdjustmentEvent;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowAdjFactorNormalizer;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * ETF 复权因子同步（checkpoint §三十五；上游 kline_sync.sync_adj_factor
 * asset_type="etf" 路径对偶）：TickFlow ex_factors 单源（fuyao 双源合并是本仓
 * 个股票14 面，上游 ETF 路径同为 tickflow-only）→ adj_factor_etf/all.parquet。
 *
 * <p><b>能力闸</b>（上游 {@code capset.has(Cap.ADJ_FACTOR)} 同语义）：档位无
 * adj_factor 能力 → 跳过 0 行不抛（none/free 档部署常态）。
 * <b>分块失败保旧</b>（上游 per-chunk try/except 同语义）：失败分块的标的保持
 * 旧前复权价直至下次成功同步——WARN 可见而非 500（管道面诚实降级）。
 * ETF 目录由管道 etf-daily-sync 步先行落盘（本步空目录 → 0 行，不自行拉目录）。
 */
@Component
public class EtfAdjFactorSyncExe {

    private static final Logger log = LoggerFactory.getLogger(EtfAdjFactorSyncExe.class);

    static final String TICKFLOW_PROVIDER = AdjustmentSyncExe.TICKFLOW_PROVIDER;
    static final String TICKFLOW_ENV_KEY = "TICKFLOW_API_KEY";

    /** ETF 因子同步批大小（上游 Cap.ADJ_FACTOR default_batch=50 同值）。 */
    static final int CHUNK_SIZE = 50;

    private final TickFlowClient client;
    private final ParquetAdjFactorRepository etfFactors;
    private final ParquetInstrumentsRepository etfInstruments;
    private final SystemDataSourceKeys systemKeys;

    public EtfAdjFactorSyncExe(TickFlowClient client,
                               @Qualifier("parquetEtfAdjFactorRepository")
                               ParquetAdjFactorRepository etfFactors,
                               @Qualifier("parquetEtfInstrumentsRepository")
                               ParquetInstrumentsRepository etfInstruments,
                               SystemDataSourceKeys systemKeys) {
        this.client = client;
        this.etfFactors = etfFactors;
        this.etfInstruments = etfInstruments;
        this.systemKeys = systemKeys;
    }

    /**
     * 同步 instruments_etf 全量标的的复权因子；返回落盘后文件行数。
     * 无 key（null）也执行——ex_factors 语义与上游一致（无 key 拉取按上游匿名档）。
     */
    public int sync() {
        if (!client.hasCapability(TickFlowClient.CAP_ADJ_FACTOR)) {
            log.info("ETF 复权因子同步跳过：adj_factor 能力未登记");
            return 0;
        }
        List<String> symbols = new ArrayList<>(etfInstruments.all().keySet());
        if (symbols.isEmpty()) {
            log.info("instruments_etf 为空（etf-daily-sync 未先行？），跳过 ETF 复权因子同步");
            return 0;
        }
        symbols.sort(String::compareTo);
        String apiKey = GlobalKeyResolution.envThenPool(System.getenv(TICKFLOW_ENV_KEY),
                () -> systemKeys.plainValue(TICKFLOW_PROVIDER));
        TickFlowAdjFactorNormalizer normalizer = new TickFlowAdjFactorNormalizer();
        int failed = 0;
        int stored = 0;
        for (int i = 0; i < symbols.size(); i += CHUNK_SIZE) {
            List<String> chunk = symbols.subList(i, Math.min(i + CHUNK_SIZE, symbols.size()));
            List<AdjustmentFactor> factors;
            try {
                factors = factorsOf(normalizer.normalize(
                        client.adjFactorsBatch(apiKey, chunk, null, null)));
            } catch (RuntimeException e) {
                // 失败分块保旧因子（上游同语义）：这些标的保持旧前复权价，WARN 可见
                failed += chunk.size();
                log.warn("ETF 复权因子分块 {}/{} 失败，该块 {} 只保持旧因子: {}",
                        i / CHUNK_SIZE + 1, (symbols.size() + CHUNK_SIZE - 1) / CHUNK_SIZE,
                        chunk.size(), e.getMessage());
                continue;
            }
            if (!factors.isEmpty()) {
                stored = etfFactors.upsert(factors);
            }
        }
        if (failed > 0) {
            log.warn("ETF 复权因子同步部分失败: {}/{} 只未获取（保持旧复权价）", failed, symbols.size());
        }
        log.info("ETF 复权因子同步完成: {} 只, 文件 {} 行", symbols.size(), stored);
        return stored;
    }

    /** 因子事件 → 因子行（exFactor null = 窗口不足/成分非法，不落不造数）。 */
    private static List<AdjustmentFactor> factorsOf(List<AdjustmentEvent> events) {
        return events.stream()
                .filter(e -> e.exFactor() != null)
                .map(e -> new AdjustmentFactor(e.symbol(), e.exDate(), e.exFactor()))
                .toList();
    }
}
