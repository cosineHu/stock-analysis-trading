package com.cosine.stock.app.realtime.executor;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.data.DataSet;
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
import java.util.Optional;

/**
 * 快照拉取（票12）：按能力路由矩阵 SNAPSHOT=FAILOVER——TickFlow 主（POST /v1/quotes），
 * 失败落 Fuyao snapshot 批量模式。API Key：请求上下文（用户 secret → 环境变量）
 * → 纯环境变量（全局轮询无用户上下文时）。
 */
@Component
public class SnapshotFetchExe implements SnapshotFetcher {

    static final String ENV_TICKFLOW_KEY = "TICKFLOW_API_KEY";
    static final String ENV_FUYAO_KEY = "FUYAO_API_KEY";

    private static final Logger log = LoggerFactory.getLogger(SnapshotFetchExe.class);

    private final TickFlowClient tickFlow;
    private final FuyaoClient fuyao;
    private final UserSecretProvider userSecrets;
    private final UserContextResolver userContext;
    private final TickFlowQuoteNormalizer tickFlowNormalizer = new TickFlowQuoteNormalizer();
    private final FuyaoSnapshotNormalizer fuyaoNormalizer = new FuyaoSnapshotNormalizer();

    public SnapshotFetchExe(TickFlowClient tickFlow, FuyaoClient fuyao,
                            UserSecretProvider userSecrets, UserContextResolver userContext) {
        this.tickFlow = tickFlow;
        this.fuyao = fuyao;
        this.userSecrets = userSecrets;
        this.userContext = userContext;
    }

    /** 拉一批标的快照（出入参 symbol 均可为裸代码，内部归一 thscode）。 */
    @Override
    public List<SnapshotQuote> fetch(List<String> symbols) {
        // 路由矩阵断言：SNAPSHOT 必为互备（TickFlow 主 → Fuyao 备）；编码错误 fail-fast
        if (ProviderRouting.route(DataSet.SNAPSHOT) != com.cosine.stock.domain.data.ProviderRoute.FAILOVER) {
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

    /** 请求上下文有登录用户 → 用户 secret 优先；全局轮询（无上下文）→ 仅环境变量。 */
    String tickFlowKey() {
        return currentUserKey("tickflow").orElseGet(() -> System.getenv(ENV_TICKFLOW_KEY));
    }

    String fuyaoKey() {
        return currentUserKey("fuyao").orElseGet(() -> System.getenv(ENV_FUYAO_KEY));
    }

    private Optional<String> currentUserKey(String provider) {
        try {
            long userId = userContext.currentUserId();
            return userSecrets.plainValue(userId, provider);
        } catch (RuntimeException noAuthContext) {
            return Optional.empty();
        }
    }
}
