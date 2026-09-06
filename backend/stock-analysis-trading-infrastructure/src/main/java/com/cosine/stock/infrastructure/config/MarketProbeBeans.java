package com.cosine.stock.infrastructure.config;

import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.domain.market.TradingDayProbe;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoTradingCalendar;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowQuoteTimestampProbe;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * 交易日探针装配（票15，票12 遗留的探测端点接入）：
 * TradingDayProbe = 权威日历（fuyao）→ 行情时间戳（TickFlow 篮子）→ UNKNOWN。
 * 结论仅用于「降档」（NOT_TRADING 不轮询），探测源不可用时保持原周几近似行为。
 */
@Configuration(proxyBeanMethods = false)
public class MarketProbeBeans {

    @Bean
    public TradingCalendar tradingCalendar(FuyaoClient fuyaoClient) {
        return new FuyaoTradingCalendar(fuyaoClient);
    }

    @Bean
    public TickFlowQuoteTimestampProbe tickFlowQuoteTimestampProbe(TickFlowClient tickFlowClient) {
        return new TickFlowQuoteTimestampProbe(tickFlowClient);
    }

    @Bean
    public TradingDayProbe tradingDayProbe(Clock clock, TradingCalendar tradingCalendar,
                                           TickFlowQuoteTimestampProbe quoteTimestampProbe) {
        return new TradingDayProbe(clock, tradingCalendar, quoteTimestampProbe);
    }
}
