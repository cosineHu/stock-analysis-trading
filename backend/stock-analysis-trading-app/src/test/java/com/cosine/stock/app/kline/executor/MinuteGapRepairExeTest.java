package com.cosine.stock.app.kline.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.market.executor.MinuteGapScanExe;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.market.RateLimitRule;
import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 分钟缺口补拉的任务闸门（.scratch/kline-repair/）：档位能力预检（403）+ 单飞行（409）。
 *
 * <p>只测闸门分支——真抓取/落盘/复查在 {@code KlineSyncRepairFlowTest} 走 HTTP 端到端
 * （WireMock 假 TickFlow）。这里刻意不发网络请求：预检与单飞行都在抓数之前返回。
 */
final class MinuteGapRepairExeTest {

    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    /** 空管道存储：find 恒空（无 RUNNING 行 → 单飞行闸放行）；claim 记内存。 */
    private static PipelineJobStore emptyJobStore(boolean running) {
        return emptyJobStore(running, true);
    }

    private static PipelineJobStore emptyJobStore(boolean running, boolean claimSucceeds) {
        return new PipelineJobStore(null) {
            @Override
            public Optional<PipelineJob> find(String jobName, LocalDate tradeDate) {
                return running
                        ? Optional.of(new PipelineJob(1L, jobName, tradeDate,
                                PipelineJobStore.STATUS_RUNNING, null, null, null, null))
                        : Optional.empty();
            }

            @Override
            public boolean claim(String jobName, LocalDate tradeDate, boolean forced) {
                return claimSucceeds;
            }
        };
    }

    private static TickFlowClient clientWithMinuteCapability(boolean hasMinute) {
        RateLimitTierTable tiers = RateLimitTierTable.of(Map.of(
                "test", hasMinute
                        ? Map.of(TickFlowClient.CAP_KLINE_MINUTE_BATCH, new RateLimitRule(30, 100))
                        : Map.of(TickFlowClient.CAP_KLINE_DAILY_BATCH, new RateLimitRule(60, 100))));
        return new TickFlowClient(WebClient.builder().baseUrl("http://127.0.0.1:1").build(),
                tiers, "test", Clock.system(CN));
    }

    private static MinuteGapRepairExe exe(TickFlowClient client, PipelineJobStore jobs) {
        DataProperties props = new DataProperties();
        props.setDir(Path.of("build", "unused").toAbsolutePath().toString());
        // 空目录 resolver：全部 symbol 判 stock——闸门用例语义不变
        AssetTypeResolver resolver = new AssetTypeResolver(
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf"),
                new ParquetInstrumentsRepository(props.getDir(), "instruments_index"));
        return new MinuteGapRepairExe(client, new ParquetMinuteKlineRepository(props.getDir()),
                new ParquetMinuteKlineRepository(props.getDir(), "kline_etf_minute"),
                resolver,
                new MinuteGapScanExe(props), jobs,
                new UserSecretProvider() {
                    @Override
                    public Optional<String> plainValue(long userId, String providerKey) {
                        return Optional.empty();
                    }
                },
                new UserContextResolver(null) {
                    @Override
                    public long currentUserId() {
                        throw new IllegalStateException("no user context in unit test");
                    }

                    @Override
                    public Long currentUserIdOrNull() {
                        return null;
                    }
                },
                Clock.system(CN));
    }

    /** 档位无 kline.minute.batch → 403（上游 _minute_allowed HTTPException(403) 同语义）。 */
    @Test
    void missingMinuteCapabilityRejectsWith403() {
        MinuteGapRepairExe exe = exe(clientWithMinuteCapability(false), emptyJobStore(false));
        assertThatThrownBy(() -> exe.startRecentRepair(List.of("600519.SH")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("当前分钟数据源不可用");
    }

    /** 已有 RUNNING 补拉任务 → 409（上游「已有数据任务正在运行」同语义）。 */
    @Test
    void concurrentRepairRejectsWith409() {
        MinuteGapRepairExe exe = exe(clientWithMinuteCapability(true), emptyJobStore(true));
        assertThatThrownBy(() -> exe.startTargetedRepair(
                Map.of(LocalDate.now(CN).minusDays(1), List.of("600519.SH"))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已有数据任务正在运行");
    }

    @Test
    void lostClaimRaceRejectsBeforeStartingRepairWorker() {
        MinuteGapRepairExe exe = exe(clientWithMinuteCapability(true), emptyJobStore(false, false));
        assertThatThrownBy(() -> exe.startTargetedRepair(
                Map.of(LocalDate.now(CN).minusDays(1), List.of("600519.SH"))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已有数据任务正在运行");
    }

    /** 两条闸门都在抓数之前返回——不该有网络异常混入（证明预检顺序正确）。 */
    @Test
    void gatesRunBeforeAnyNetworkIo() {
        MinuteGapRepairExe exe = exe(clientWithMinuteCapability(false), emptyJobStore(false));
        assertThatThrownBy(() -> exe.startRecentRepair(List.of("600519.SH")))
                .satisfies(e -> assertThat(e).isNotInstanceOf(UncheckedIOException.class))
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("Connection refused"));
    }
}
