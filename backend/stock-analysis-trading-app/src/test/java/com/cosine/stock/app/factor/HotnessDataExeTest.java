package com.cosine.stock.app.factor;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.domain.market.HotListRow;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.hotness.FuyaoHotSnapshotRepository;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
 * 票 M4-08：热度数据面执行器（WireMock 假上游 + 可拨钟 + 假累积仓）：
 * TTL 正缓存（同(用户,榜型)单次上游调用）、负缓存（3002/无 key 整个 TTL 至多
 * 一次——无 key 零网络）、TTL 过期重拉、单飞（并发 refresh 合并为一次拉取）、
 * 快照累积（归一行入表 + 保留窗口惰性清理）、排名走势累积与无 key 不触发。
 */
class HotnessDataExeTest {

    static final Path FIXTURES =
            Path.of("../stock-analysis-trading-infrastructure/src/test/resources/fuyao");

    static final long USER = 42L;
    static final Instant T0 = Instant.parse("2026-09-08T01:00:00Z");

    WireMockServer upstream;
    List<Duration> sleeps;
    final AtomicReference<Instant> now = new AtomicReference<>(T0);

    // 假累积仓：记录 upsert/清理调用（构造器传 null jdbc——纯覆写不触库）
    final List<String> upsertCalls = new ArrayList<>();
    final AtomicInteger retentionCalls = new AtomicInteger();
    final FuyaoHotSnapshotRepository fakeRepository = new FuyaoHotSnapshotRepository(null) {
        @Override
        public void upsertBatch(LocalDate snapshotDate, String board,
                                List<SnapshotInsert> rows) {
            upsertCalls.add(snapshotDate + "|" + board + "|" + rows.size());
        }

        @Override
        public int deleteBefore(LocalDate cutoff) {
            retentionCalls.incrementAndGet();
            return 0;
        }
    };

    @BeforeEach
    void start() {
        upstream = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        upstream.start();
        sleeps = new ArrayList<>();
        upsertCalls.clear();
        retentionCalls.set(0);
        now.set(T0);
    }

    @AfterEach
    void stop() {
        upstream.stop();
    }

    HotnessDataExe exe(boolean withKey) {
        FuyaoClient client = new FuyaoClient(
                WebClient.builder().baseUrl(upstream.baseUrl()).build(), sleeps::add);
        UserSecretProvider secrets = withKey
                ? (userId, provider) -> Optional.of("user-key")
                : (userId, provider) -> Optional.empty();
        HotnessDataExe exe = new HotnessDataExe(client, secrets, fakeRepository,
                new Clock() {
                    @Override
                    public ZoneId getZone() {
                        return ZoneId.of("UTC");
                    }

                    @Override
                    public Clock withZone(ZoneId zone) {
                        return this;
                    }

                    @Override
                    public Instant instant() {
                        return now.get();
                    }
                }, 300, 365) {
            @Override
            String fuyaoKey(long userId) {
                // 覆写规避进程环境变量 FUYAO_API_KEY 不确定性（AnomalyReasonExeTest 先例）
                return withKey ? "user-key" : null;
            }
        };
        return exe;
    }

    void stubHotList(String bodyFile) throws Exception {
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(Files.readString(FIXTURES.resolve(bodyFile)))));
    }

    // ---------------- TTL 正缓存 ----------------

    @Test
    void positiveCacheHitsWithinTtlSingleUpstreamCall() throws Exception {
        stubHotList("hot-stock-list-ok.json");
        HotnessDataExe exe = exe(true);

        Map<String, HotListRow> first = exe.refresh(USER);
        Map<String, HotListRow> second = exe.refresh(USER);
        Map<String, HotListRow> third = exe.refresh(USER, HotnessDataExe.Board.HOT);

        assertThat(first).hasSize(3);
        assertThat(second).isSameAs(first);
        assertThat(third).isSameAs(first);
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))))
                .hasSize(1);   // TTL 窗内至多一次上游调用
        assertThat(sleeps).isEmpty();
    }

    @Test
    void boardsAreCachedIndependently() throws Exception {
        stubHotList("hot-stock-list-ok.json");
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/special-data/skyrocket-list"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(Files.readString(FIXTURES.resolve("skyrocket-list-ok.json")))));
        HotnessDataExe exe = exe(true);

        assertThat(exe.refresh(USER, HotnessDataExe.Board.HOT)).hasSize(3);
        assertThat(exe.refresh(USER, HotnessDataExe.Board.SKYROCKET)).hasSize(2);
        exe.refresh(USER, HotnessDataExe.Board.HOT);
        exe.refresh(USER, HotnessDataExe.Board.SKYROCKET);

        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))))
                .hasSize(1);
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/skyrocket-list"))))
                .hasSize(1);
    }

    @Test
    void ttlExpiryRefetches() throws Exception {
        stubHotList("hot-stock-list-ok.json");
        HotnessDataExe exe = exe(true);

        exe.refresh(USER);
        now.set(T0.plusSeconds(301));   // 越过 TTL（300s）
        exe.refresh(USER);

        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))))
                .hasSize(2);   // 过期后重拉
    }

    // ---------------- 负缓存 ----------------

    @Test
    void notReady3002NegativeCachesWholeTtl() throws Exception {
        stubHotList("error-3002.json");
        HotnessDataExe exe = exe(true);

        assertThat(exe.refresh(USER)).isEmpty();
        assertThat(exe.refresh(USER)).isEmpty();
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))))
                .hasSize(1);   // 3002 整个 TTL 至多一次——不重试风暴
        assertThat(sleeps).isEmpty();
    }

    @Test
    void missingKeyTriggersNoNetworkAndNegativeCaches() throws Exception {
        stubHotList("hot-stock-list-ok.json");
        HotnessDataExe exe = exe(false);

        assertThat(exe.refresh(USER)).isEmpty();
        assertThat(exe.refresh(USER)).isEmpty();
        // 无 key 不触发：零上游调用（工单「无 key 不触发」+「零报错」语义）
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))))
                .isEmpty();
    }

    // ---------------- 单飞 ----------------

    @Test
    void concurrentRefreshesMergeIntoSingleFlight() throws Exception {
        stubHotList("hot-stock-list-ok.json");
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withFixedDelay(300)
                        .withBody(Files.readString(FIXTURES.resolve("hot-stock-list-ok.json")))));
        HotnessDataExe exe = exe(true);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch gate = new CountDownLatch(1);
            List<Future<Map<String, HotListRow>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    gate.await();
                    return exe.refresh(USER);
                }));
            }
            gate.countDown();   // 同时放行
            for (Future<Map<String, HotListRow>> future : futures) {
                assertThat(future.get(15, TimeUnit.SECONDS)).hasSize(3);
            }
        } finally {
            pool.shutdownNow();
        }
        // 单飞：并发请求合并为一次上游调用
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))))
                .hasSize(1);
    }

    // ---------------- 快照累积 ----------------

    @Test
    void successfulFetchAccumulatesAndRunsRetention() throws Exception {
        stubHotList("hot-stock-list-ok.json");
        HotnessDataExe exe = exe(true);

        exe.refresh(USER);

        // 拉取日（Asia/Shanghai）= 2026-09-08；归一后 3 行（畸形行不入）入 hot 榜
        assertThat(upsertCalls).hasSize(1);
        assertThat(upsertCalls.get(0)).isEqualTo("2026-09-08|hot|3");
        assertThat(retentionCalls.get()).isEqualTo(1);   // 保留窗口惰性清理随拉取执行
    }

    @Test
    void negativeOutcomesSkipAccumulation() throws Exception {
        stubHotList("error-3002.json");
        HotnessDataExe exe = exe(true);
        exe.refresh(USER);
        assertThat(upsertCalls).isEmpty();   // 未就绪不入表
        assertThat(retentionCalls.get()).isZero();
    }

    // ---------------- 排名走势 ----------------

    @Test
    void rankTrendAccumulatesPointsPerDate() throws Exception {
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/special-data/hot-stock-rank-trend"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(Files.readString(
                                FIXTURES.resolve("hot-stock-rank-trend-ok.json")))));
        HotnessDataExe exe = exe(true);

        List<?> rows = exe.rankTrend(USER, "600519.SH",
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 31));

        assertThat(rows).hasSize(3);   // 畸形 date 行归一层已跳过
        // 有排名点按日累积（rank=null 行跳过）；畸形 date 行不入表
        assertThat(upsertCalls).containsExactlyInAnyOrder(
                "2025-01-02|hot|1", "2025-01-03|hot|1");
        assertThat(retentionCalls.get()).isZero();   // 走势查询不触发保留窗口清理
        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-rank-trend")))
                .get(0);
        assertThat(request.getUrl()).contains("thscode=600519.SH")
                .contains("start_date=2025-01-01").contains("end_date=2025-01-31");
    }

    @Test
    void rankTrendWithoutKeyReturnsEmptyZeroNetwork() throws Exception {
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/special-data/hot-stock-rank-trend"))
                .willReturn(aResponse().withBody("{}")));
        HotnessDataExe exe = exe(false);

        assertThat(exe.rankTrend(USER, "600519.SH",
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 31))).isEmpty();
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-rank-trend"))))
                .isEmpty();   // 无 key 不触发（零网络）
    }
}
