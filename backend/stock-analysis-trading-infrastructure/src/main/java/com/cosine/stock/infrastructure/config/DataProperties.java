package com.cosine.stock.infrastructure.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 数据面配置（票10）：本地数据目录 + TickFlow 上游。
 */
@ConfigurationProperties(prefix = "app.data")
public class DataProperties {

    /** 本地数据根目录（TSP 兼容：{dir}/kline_daily/date=YYYY-MM-DD/part.parquet）。 */
    private String dir = "./data";

    private final Tickflow tickflow = new Tickflow();

    private final Fuyao fuyao = new Fuyao();

    public String getDir() {
        return dir;
    }

    public void setDir(String dir) {
        this.dir = dir;
    }

    public Tickflow getTickflow() {
        return tickflow;
    }

    public Fuyao getFuyao() {
        return fuyao;
    }

    /** Fuyao 上游（同花顺金融数据服务，ADR-0003 双主源之一）。 */
    public static class Fuyao {

        /** 契约 base url（docs/api/README.md）。 */
        private String baseUrl = "https://fuyao.aicubes.cn";

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }
    }

    /** TickFlow 上游（none/free 档运行时应指向 free-api 服务器）。 */
    public static class Tickflow {

        /** 付费端点默认；none/free 档部署时配 https://free-api.tickflow.org。 */
        private String baseUrl = "https://api.tickflow.org";

        /** 限速档位（tiers.yaml 语义）：none/free/starter/pro/expert。 */
        private String tier = "none";

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getTier() {
            return tier;
        }

        public void setTier(String tier) {
            this.tier = tier;
        }
    }
}
