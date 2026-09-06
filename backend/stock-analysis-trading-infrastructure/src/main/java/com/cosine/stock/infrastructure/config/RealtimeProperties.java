package com.cosine.stock.infrastructure.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * 实时行情配置（票12）：SSE 推送 + 盘中轮询。
 * app.realtime.*：SSE 连接语义；app.poll.*：全局单例轮询任务。
 */
@ConfigurationProperties(prefix = "app")
public class RealtimeProperties {

    private final Realtime realtime = new Realtime();
    private final Poll poll = new Poll();

    public Realtime getRealtime() {
        return realtime;
    }

    public Poll getPoll() {
        return poll;
    }

    /** SSE 推送（api-contract §2.1 /api/intraday/stream）。 */
    public static class Realtime {

        /** 心跳间隔（秒）：注释行 : heartbeat 保活，防中间层空闲断连。 */
        private int heartbeatSec = 15;

        /** 单用户并发 SSE 连接上限：超出 → 429（防止连接数随页面放大）。 */
        private int maxConnectionsPerUser = 5;

        public int getHeartbeatSec() {
            return heartbeatSec;
        }

        public void setHeartbeatSec(int heartbeatSec) {
            this.heartbeatSec = heartbeatSec;
        }

        public int getMaxConnectionsPerUser() {
            return maxConnectionsPerUser;
        }

        public void setMaxConnectionsPerUser(int maxConnectionsPerUser) {
            this.maxConnectionsPerUser = maxConnectionsPerUser;
        }
    }

    /** 盘中轮询任务（全局单例，不随用户数放大）。 */
    public static class Poll {

        /** 轮询间隔（秒，fixedDelay 语义：上一轮结束后再计时）。 */
        private int intervalSec = 10;

        /** 轮询标的池（thscode；后续接 watchlist 订阅放大）。 */
        private List<String> symbols = List.of("600519.SH", "000001.SZ");

        /**
         * 交易时段门控：仅连续竞价+工作日轮询（MarketSessions；节假日探针
         * 探测端点待 15 号票接入，当前为周几近似口径）。
         */
        private boolean tradingHoursGate = true;

        public int getIntervalSec() {
            return intervalSec;
        }

        public void setIntervalSec(int intervalSec) {
            this.intervalSec = intervalSec;
        }

        public List<String> getSymbols() {
            return symbols;
        }

        public void setSymbols(List<String> symbols) {
            this.symbols = symbols;
        }

        public boolean isTradingHoursGate() {
            return tradingHoursGate;
        }

        public void setTradingHoursGate(boolean tradingHoursGate) {
            this.tradingHoursGate = tradingHoursGate;
        }
    }
}
