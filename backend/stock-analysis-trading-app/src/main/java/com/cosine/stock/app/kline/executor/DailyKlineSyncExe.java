package com.cosine.stock.app.kline.executor;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.market.InstrumentTable;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowDailyNormalizer;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 日K同步（票10）：TickFlow 拉取 → 归一（thscode/北京交易日/null 保留）→ Parquet 落盘。
 * API Key 走设置链：用户 user_secrets(tickflow) → 环境变量 TICKFLOW_API_KEY → 无 key（free-api 通道）。
 */
@Component
public class DailyKlineSyncExe {

    public static final String PROVIDER_KEY = "tickflow";
    static final String ENV_KEY = "TICKFLOW_API_KEY";

    private final TickFlowClient client;
    private final TickFlowDailyNormalizer normalizer = new TickFlowDailyNormalizer();
    private final ParquetKlineRepository repository;
    private final UserSecretProvider userSecrets;
    private final UserContextResolver userContext;

    public DailyKlineSyncExe(TickFlowClient client, ParquetKlineRepository repository,
                             UserSecretProvider userSecrets, UserContextResolver userContext) {
        this.client = client;
        this.repository = repository;
        this.userSecrets = userSecrets;
        this.userContext = userContext;
    }

    /** 同步指定标的（symbol 可为裸代码，内部归一为 thscode）；返回落盘行数。 */
    public int sync(List<String> symbols, int count) {
        InstrumentTable instruments = InstrumentTable.of(symbols);
        List<String> thscodes = instruments.thscodes().stream().toList();
        String apiKey = resolveApiKey();
        var raw = client.dailyBatch(apiKey, thscodes, count, null, null);
        List<KlineRow> rows = normalizer.normalize(raw);
        return repository.upsert(rows);
    }

    String resolveApiKey() {
        long userId = userContext.currentUserId();
        Optional<String> userKey = userSecrets.plainValue(userId, PROVIDER_KEY);
        return userKey.orElseGet(() -> System.getenv(ENV_KEY));
    }
}
