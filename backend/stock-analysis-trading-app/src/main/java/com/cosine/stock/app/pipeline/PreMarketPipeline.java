package com.cosine.stock.app.pipeline;

import com.cosine.stock.domain.market.TradingDayProbe;
import com.cosine.stock.domain.market.TradingDayVerdict;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 盘前管道（票15）：交易日探针预热（权威日历刷新 + 结论缓存写入）。
 * 故意保持轻量——重活（数据同步）在盘后管道；探针源不可用不算失败
 * （UNKNOWN 语义，盘中按周几近似继续）。
 */
@Component
public class PreMarketPipeline implements MarketPipeline {

    public static final String NAME = "pre-market";

    private static final Logger log = LoggerFactory.getLogger(PreMarketPipeline.class);

    private final Optional<TradingDayProbe> tradingDayProbe;

    public PreMarketPipeline(Optional<TradingDayProbe> tradingDayProbe) {
        this.tradingDayProbe = tradingDayProbe;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public void execute() {
        TradingDayProbe probe = tradingDayProbe.orElse(null);
        if (probe == null) {
            log.info("pre-market warmup: no trading day probe wired (weekday approximation)");
            return;
        }
        TradingDayVerdict verdict = probe.isTradingDay();
        log.info("pre-market warmup: trading day verdict = {}", verdict);
    }
}
