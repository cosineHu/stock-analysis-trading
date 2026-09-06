package com.cosine.stock.app.realtime.executor;

import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.data.DataSet;
import com.cosine.stock.domain.data.ProviderRoute;
import com.cosine.stock.domain.data.ProviderRouting;
import com.cosine.stock.domain.market.InstrumentTable;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoSnapshotNormalizer;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowException;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowQuoteNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 快照拉取（票12）：按能力路由矩阵 SNAPSHOT=FAILOVER——TickFlow 主（POST /v1/quotes），
 * 失败落 Fuyao snapshot 批量模式。API Key 走 SYSTEM 链（票18 边界修复 §9.7-C）：
 * 环境变量 → sys_data_source_pool（SYSTEM 凭证池）。
 * <b>本类服务全局轮询单例（IntradayQuotePoller），绝不读取用户 user_secrets</b>——
 * 快照缓存与 SSE 广播全局共享，不随用户数放大，用户凭证仅用于用户触发的按需取数。
 */
@Component
public class SnapshotFetchExe implements SnapshotFetcher {

    static final String ENV_TICKFLOW_KEY = "TICKFLOW_API_KEY";
    static final String ENV_FUYAO_KEY = "FUYAO_API_KEY";

    private static final Logger log = LoggerFactory.getLogger(SnapshotFetchExe.class);

    private final TickFlowClient tickFlow;
    private final FuyaoClient fuyao;
    private final SystemDataSourceKeys systemKeys;
    private final TickFlowQuoteNormalizer tickFlowNormalizer = new TickFlowQuoteNormalizer();
    private final FuyaoSnapshotNormalizer fuyaoNormalizer = new FuyaoSnapshotNormalizer();

    public SnapshotFetchExe(TickFlowClient tickFlow, FuyaoClient fuyao,
                            SystemDataSourceKeys systemKeys) {
        this.tickFlow = tickFlow;
        this.fuyao = fuyao;
        this.systemKeys = systemKeys;
    }

    /** 拉一批标的快照（出入参 symbol 均可为裸代码，内部归一 thscode）。 */
    @Override
    public List<SnapshotQuote> fetch(List<String> symbols) {
        // 路由矩阵断言：SNAPSHOT 必为互备（TickFlow 主 → Fuyao 备）；编码错误 fail-fast
        if (ProviderRouting.route(DataSet.SNAPSHOT) != ProviderRoute.FAILOVER) {
            throw new IllegalStateException("SNAPSHOT route changed: failover contract violated");
        }
        List<String> thscodes = InstrumentTable.of(symbols).thscodes().stream().toList();
        if (thscodes.isEmpty()) {
            return List.of();
        }
        try {
            return tickFlowNormalizer.normalize(tickFlow.quotesBatch(tickFlowKey(), thscodes));
        } catch (RuntimeException e) {
            log.warn("tickflow snapshot failed, falling back to fuyao: {}", e.getMessage());
            return fuyaoNormalizer.normalize(
                    fuyao.snapshot(fuyaoKey(), thscodes).orElseThrow(
                            () -> new IllegalStateException("fuyao snapshot not ready (3002)")));
        }
    }

    /** SYSTEM 链（票18 AC4）：env 优先 → 凭证池兜底；无用户密钥层。 */
    String tickFlowKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(ENV_TICKFLOW_KEY),
                () -> systemKeys.plainValue("tickflow"));
    }

    String fuyaoKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(ENV_FUYAO_KEY),
                () -> systemKeys.plainValue("fuyao"));
    }
}
