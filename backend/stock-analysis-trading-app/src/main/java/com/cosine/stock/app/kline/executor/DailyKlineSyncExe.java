package com.cosine.stock.app.kline.executor;

import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.market.InstrumentTable;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowDailyNormalizer;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 日K同步（票10）：TickFlow 拉取 → 归一（thscode/北京交易日/null 保留）→ Parquet 落盘。
 * API Key 走 SYSTEM 链（票18 边界修复 §9.7-C）：环境变量 TICKFLOW_API_KEY →
 * sys_data_source_pool（SYSTEM 凭证池）→ 无 key（free-api 通道）。
 * <b>本类属全局管道（PostMarketPipeline 步骤），绝不读取用户 user_secrets</b>——
 * 用户凭证仅用于用户触发的按需取数。
 */
@Component
public class DailyKlineSyncExe {

    public static final String PROVIDER_KEY = "tickflow";
    static final String ENV_KEY = "TICKFLOW_API_KEY";

    private final TickFlowClient client;
    private final TickFlowDailyNormalizer normalizer = new TickFlowDailyNormalizer();
    private final ParquetKlineRepository repository;
    private final SystemDataSourceKeys systemKeys;

    public DailyKlineSyncExe(TickFlowClient client, ParquetKlineRepository repository,
                             SystemDataSourceKeys systemKeys) {
        this.client = client;
        this.repository = repository;
        this.systemKeys = systemKeys;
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

    /** SYSTEM 链：env 优先 → 凭证池兜底（无用户密钥层，票18 AC4）。 */
    String resolveApiKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(ENV_KEY),
                () -> systemKeys.plainValue(PROVIDER_KEY));
    }
}
