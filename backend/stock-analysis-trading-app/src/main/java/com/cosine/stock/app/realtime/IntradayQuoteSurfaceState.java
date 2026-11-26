package com.cosine.stock.app.realtime;

import com.cosine.stock.domain.market.TradingDayProbe;
import com.cosine.stock.domain.market.TradingDayVerdict;
import com.cosine.stock.infrastructure.config.RealtimeProperties;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 实时面状态的生产实现（M148）：enabled = 轮询器在跑；interval = 配置；交易日 =
 * 探针结论（未注入/UNKNOWN/探针异常 → null，判定侧退化为周几近似——与轮询器
 * 「UNKNOWN 不阻塞」同口径）。
 */
@Component
public class IntradayQuoteSurfaceState implements QuoteSurfaceState {

    private static final Logger log = LoggerFactory.getLogger(IntradayQuoteSurfaceState.class);

    private final IntradayQuotePoller poller;
    private final RealtimeProperties properties;
    private final Optional<TradingDayProbe> probe;

    public IntradayQuoteSurfaceState(IntradayQuotePoller poller, RealtimeProperties properties,
                                     Optional<TradingDayProbe> probe) {
        this.poller = poller;
        this.properties = properties;
        this.probe = probe;
    }

    @Override
    public boolean enabled() {
        return poller.isRunning();
    }

    @Override
    public long intervalSec() {
        return Math.max(1, properties.getPoll().getIntervalSec());
    }

    @Override
    public Boolean trading() {
        TradingDayProbe p = probe.orElse(null);
        if (p == null) {
            return null;
        }
        try {
            TradingDayVerdict verdict = p.isTradingDay();
            if (verdict == TradingDayVerdict.TRADING) {
                return Boolean.TRUE;
            }
            if (verdict == TradingDayVerdict.NOT_TRADING) {
                return Boolean.FALSE;
            }
            return null;
        } catch (RuntimeException e) {
            log.debug("trading day probe failed for quote freshness: {}", e.getMessage());
            return null;
        }
    }
}
