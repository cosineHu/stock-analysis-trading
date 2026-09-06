package com.cosine.stock.infrastructure.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.LocalTime;
import java.util.List;

/**
 * 实时行情配置（票12）：SSE 推送 + 盘中轮询。
 * app.realtime.*：SSE 连接语义；app.poll.*：全局单例轮询任务。
 */
@ConfigurationProperties(prefix = "app")
public class RealtimeProperties {

    private final Realtime realtime = new Realtime();
    private final Poll poll = new Poll();
    private final Pipeline pipeline = new Pipeline();

    public Realtime getRealtime() {
        return realtime;
    }

    public Poll getPoll() {
        return poll;
    }

    public Pipeline getPipeline() {
        return pipeline;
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
         * 交易时段门控：仅连续竞价+工作日轮询（MarketSessions）；
         * 节假日由交易日探针（票15）进一步剔除，探针不可用时保持周几近似。
         */
        private boolean tradingHoursGate = true;

        /** 节假日探针开关（票15）：true = NOT_TRADING 剔除轮询，UNKNOWN/失败不阻塞。 */
        private boolean tradingDayProbe = true;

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

        public boolean isTradingDayProbe() {
            return tradingDayProbe;
        }

        public void setTradingDayProbe(boolean tradingDayProbe) {
            this.tradingDayProbe = tradingDayProbe;
        }
    }

    /**
     * 盘前盘后管道（票15）。调度口径：fixedDelay 轮询 + 北京时间窗口门控
     * （到达窗口起点后每 checkIntervalSec 检查一次，未 SUCCEEDED 即续跑——
     * 崩溃重启 / 窗口内失败均可自愈，不依赖精确 cron）。
     */
    public static class Pipeline {

        /** 管道总开关（默认开）。 */
        private boolean enabled = true;

        /** 窗口检查间隔（秒，fixedDelay 语义）。 */
        private int checkIntervalSec = 60;

        /** 盘前窗口起点（北京时区）：交易日历探针预热。 */
        private LocalTime preMarketStart = LocalTime.of(9, 0);

        /** 盘后窗口起点（北京时区）：日K同步 + 复权同步 + 质量校验。 */
        private LocalTime postMarketStart = LocalTime.of(15, 30);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getCheckIntervalSec() {
            return checkIntervalSec;
        }

        public void setCheckIntervalSec(int checkIntervalSec) {
            this.checkIntervalSec = checkIntervalSec;
        }

        public LocalTime getPreMarketStart() {
            return preMarketStart;
        }

        public void setPreMarketStart(LocalTime preMarketStart) {
            this.preMarketStart = preMarketStart;
        }

        public LocalTime getPostMarketStart() {
            return postMarketStart;
        }

        public void setPostMarketStart(LocalTime postMarketStart) {
            this.postMarketStart = postMarketStart;
        }
    }
}
