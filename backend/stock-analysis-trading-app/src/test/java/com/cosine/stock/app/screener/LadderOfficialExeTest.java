package com.cosine.stock.app.screener;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.market.LimitUpPoolEntry;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.matching.EqualToPattern;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M3-02 S2（编排缝）：{@link LadderOfficialExe} 手工装配（不起 Spring）——
 * TTL 缓存（同键二读不打上游、过期重取）、3002 未就绪负缓存、SYSTEM 链无 key
 * 短路、竞价落定窗口（final 优先 live 兜底 + 窗口外不取）。fuyaoKey 子类覆写
 * 以规避进程环境变量（FUYAO_API_KEY）不确定性；时钟可推进。
 */
class LadderOfficialExeTest {

    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final String POOL_PATH = "/api/a-share/special-data/limit-up-pool";
    static final String BREAK_PATH = "/api/a-share/special-data/limit-break-pool";
    static final String AUCTION_PATH = "/api/a-share/auction/snapshot";

    static final String OK_ENVELOPE = """
            {"code":0,"message":"ok","request_id":"r","data":{
              "timestamp":1757150400000,
              "pagination":{"total":1,"pages":1,"size":200,"page":1},
              "item":[{"thscode":"600001.SH","ticker":"600001","name":"连板序列股",
                       "is_st":false,"is_new":false,"last_price":13.31,
                       "price_change_ratio_pct":10.0,"limit_up_time":"09:32:00",
                       "limit_up_reason":"题材","continue_day_text":"3 连板",
                       "continue_day_cnt":3,"seal_money":52000000.0,
                       "max_seal_money":61000000.0}]}}
            """;
    static final String BREAK_ENVELOPE = """
            {"code":0,"message":"ok","request_id":"r","data":{
              "timestamp":1757150400000,
              "pagination":{"total":0,"pages":0,"size":200,"page":1},
              "item":[]}}
            """;
    static final String LADDER_ENVELOPE = """
            {"code":0,"message":"ok","request_id":"r","data":{
              "timestamp":1757150400000,
              "window":{"length":30,"date_list":["2026-09-07"],"board_caps":{}},
              "item":[]}}
            """;
    static final String ERROR_3002 =
            "{\"code\":3002,\"message\":\"data not ready yet\",\"request_id\":\"r\",\"data\":null}";
    static final String AUCTION_FINAL_OK = """
            {"code":0,"message":"ok","request_id":"r","data":{
              "timestamp":1757150400000,"auction_phase":"final","data_status":"ready","total":1,
              "item":[{"thscode":"600001.SH","ticker":"600001","name":"连板序列股",
                       "auction_price":14.64,"auction_pct":10.0,"auction_volume":100.0,
                       "auction_amount":146400.0,"auction_unmatched":null,
                       "pre_close_price":13.31,"open_price":14.64,"last_price":14.64,
                       "float_market_cap":null}]}}
            """;
    static final String AUCTION_LIVE_OK = """
            {"code":0,"message":"ok","request_id":"r","data":{
              "timestamp":1757150400000,"auction_phase":"live","data_status":"matching","total":1,
              "item":[{"thscode":"600001.SH","ticker":"600001","name":"连板序列股",
                       "auction_price":14.5,"auction_pct":8.94,"auction_volume":90.0,
                       "auction_amount":130500.0,"auction_unmatched":32.0,
                       "pre_close_price":13.31,"open_price":null,"last_price":null,
                       "float_market_cap":null}]}}
            """;

    WireMockServer upstream;
    List<Duration> sleeps;
    MutableClock clock;

    @BeforeEach
    void start() {
        upstream = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        upstream.start();
        sleeps = new ArrayList<>();
        // 2026-09-07（周一）09:20 上海时区：竞价窗口内
        clock = new MutableClock(ZonedDateTime.of(2026, 9, 7, 9, 20, 0, 0, SHANGHAI).toInstant());
    }

    @AfterEach
    void stop() {
        upstream.stop();
    }

    /** 无密钥路径（SYSTEM 链空）：覆盖 fuyaoKey 隔离进程环境。 */
    LadderOfficialExe exeWithoutKey() {
        return newExe(null, 20);
    }

    LadderOfficialExe exe(long ttlSec) {
        return newExe("wk-sys-pool-key", ttlSec);
    }

    LadderOfficialExe newExe(String key, long ttlSec) {
        FuyaoClient client = new FuyaoClient(
                WebClient.builder().baseUrl(upstream.baseUrl()).build(), sleeps::add);
        SystemDataSourceKeys pool = provider -> Optional.ofNullable(key);
        // M155：竞价窗偏好桩（enabled + 09:15–09:30，与既有时钟夹具 09:20 同窗）
        com.cosine.stock.app.setting.executor.AuctionWindowPrefExe pref =
                new com.cosine.stock.app.setting.executor.AuctionWindowPrefExe(null, "09:15", "09:30") {
                    @Override
                    public Window effective() {
                        return new Window(true, LocalTime.parse("09:15"),
                                LocalTime.parse("09:30"), "09:15:00", "09:30:00");
                    }
                };
        return new LadderOfficialExe(client, pool, clock, ttlSec, 25, "09:15", "09:30", pref) {
            @Override
            String fuyaoKey() {
                return key;
            }
        };
    }

    void stub(String path, String body) {
        upstream.stubFor(get(urlPathEqualTo(path))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    // ---------------- TTL 缓存 ----------------

    @Test
    void poolsCachedWithinTtlAndRefetchedAfterExpiry() {
        stub(POOL_PATH, OK_ENVELOPE);
        stub(BREAK_PATH, BREAK_ENVELOPE);
        stub("/api/a-share/special-data/limit-up-ladder", LADDER_ENVELOPE);
        LadderOfficialExe exe = exe(60);
        LocalDate day = LocalDate.of(2026, 9, 7);

        Optional<LadderOfficialExe.OfficialPools> first = exe.pools(day);
        assertThat(first).isPresent();
        assertThat(first.get().limitUps()).hasSize(1);
        LimitUpPoolEntry up = first.get().limitUps().get(0);
        assertThat(up.sealMoney()).isEqualTo(5.2e7);
        assertThat(first.get().breaks()).isEmpty();
        assertThat(first.get().dataTimestampMs()).isEqualTo(1757150400000L);

        // TTL 内二读：零新增上游请求（盘中重复刷天梯不打爆上游）
        exe.pools(day);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(POOL_PATH)))).hasSize(1);

        // 过期后：重取
        clock.advance(Duration.ofSeconds(61));
        exe.pools(day);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(POOL_PATH)))).hasSize(2);
    }

    @Test
    void poolsNegativeResultCachedWithinTtl() {
        stub(POOL_PATH, ERROR_3002);
        LadderOfficialExe exe = exe(60);
        LocalDate day = LocalDate.of(2026, 9, 7);

        // 3002 未就绪 → empty（数据未就绪禁止补零，官方缺席回退本地）
        assertThat(exe.pools(day)).isEmpty();
        assertThat(exe.pools(day)).isEmpty();
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(POOL_PATH)))).hasSize(1);
    }

    // ---------------- SYSTEM 密钥链 ----------------

    @Test
    void missingKeyShortCircuitsWithoutUpstreamCall() {
        LadderOfficialExe exe = exeWithoutKey();
        assertThat(exe.pools(LocalDate.of(2026, 9, 7))).isEmpty();
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(POOL_PATH)))).isEmpty();
    }

    // ---------------- 竞价落定窗口 ----------------

    @Test
    void auctionPrefersFinalAndFallsBackToLive() {
        LadderOfficialExe exe = exe(60);
        // final 未就绪（3002）→ live 兜底（09:25 落定窗口语义）
        upstream.stubFor(get(urlPathEqualTo(AUCTION_PATH))
                .withQueryParam("stage", new EqualToPattern("final"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(ERROR_3002)));
        upstream.stubFor(get(urlPathEqualTo(AUCTION_PATH))
                .withQueryParam("stage", new EqualToPattern("live"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(AUCTION_LIVE_OK)));
        LocalDate day = LocalDate.of(2026, 9, 7);

        Optional<List<AuctionQuote>> quotes = exe.auction(day, List.of("600001.SH"));
        assertThat(quotes).isPresent();
        assertThat(quotes.get().get(0).auctionPct()).isEqualTo(8.94);   // live 兜底命中
        var requests = upstream.findAll(getRequestedFor(urlPathEqualTo(AUCTION_PATH)));
        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).getUrl()).contains("stage=final");   // 09:25 落定：final 优先
        assertThat(requests.get(1).getUrl()).contains("stage=live");
    }

    @Test
    void auctionFinalWinsWhenReady() {
        LadderOfficialExe exe = exe(60);
        stub(AUCTION_PATH, AUCTION_FINAL_OK);
        Optional<List<AuctionQuote>> quotes = exe.auction(LocalDate.of(2026, 9, 7),
                List.of("600001.SH"));
        assertThat(quotes).isPresent();
        assertThat(quotes.get().get(0).auctionPrice()).isEqualTo(14.64);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(AUCTION_PATH)))).hasSize(1);
    }

    @Test
    void auctionBothStagesMissingReturnsEmpty() {
        LadderOfficialExe exe = exe(60);
        stub(AUCTION_PATH, ERROR_3002);
        assertThat(exe.auction(LocalDate.of(2026, 9, 7), List.of("600001.SH"))).isEmpty();
        // final + live 各一次，皆缺 → empty（sealed_* 缺省 null 降级）
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(AUCTION_PATH)))).hasSize(2);
    }

    @Test
    void auctionOutsideWindowSkipsUpstream() {
        LadderOfficialExe exe = exe(60);
        stub(AUCTION_PATH, AUCTION_FINAL_OK);
        // 窗口外（同日 14:00）：不取竞价（连续时段官方池为权威口径）
        clock.set(ZonedDateTime.of(2026, 9, 7, 14, 0, 0, 0, SHANGHAI).toInstant());
        assertThat(exe.auction(LocalDate.of(2026, 9, 7), List.of("600001.SH"))).isEmpty();
        // 非 as_of 今日：窗口判定不通过
        clock.set(ZonedDateTime.of(2026, 9, 7, 9, 20, 0, 0, SHANGHAI).toInstant());
        assertThat(exe.auction(LocalDate.of(2026, 9, 4), List.of("600001.SH"))).isEmpty();
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(AUCTION_PATH)))).isEmpty();
    }

    // ---------------- 可推进时钟 ----------------

    static final class MutableClock extends Clock {

        private volatile Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration d) {
            instant = instant.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return SHANGHAI;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;    // 测试桩：区切换不改变瞬时值语义
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
