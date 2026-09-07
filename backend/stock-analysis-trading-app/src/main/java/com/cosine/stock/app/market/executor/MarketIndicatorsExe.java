package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.MarketIndicators;
import com.cosine.stock.domain.indicator.MarketIndicatorsCalculator;
import com.cosine.stock.domain.indicator.TemperatureWeights;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 市场级派生指标计算（票 M2-05；§10.1 四件）：读当日 enriched 快照 + 回看窗口
 * （{@link #HISTORY_WINDOW_DAYS} 分区）→ {@link MarketIndicatorsCalculator} 纯域
 * 计算 → market_indicators Parquet 落盘（同日重算 upsert 幂等——重跑即以最新
 * 权重覆盖）。
 *
 * <p><b>温度权重（用户级、即时生效）</b>：经 {@link SettingResolveQryExe} 配置链
 * 按传入 userId 即时解析（{@code market.temperature.weights}，V9 注册，USER
 * scope；链 = 注册表默认 → SYSTEM 覆盖 → 用户覆盖）。userId 由调用面决定：
 * <ul>
 *   <li>盘后管道 = 执行用户上下文（调度面为借用的首个 ACTIVE ADMIN，rerun 为调用
 *       管理员——{@code PostMarketPipeline} 经 UserContextResolver 传入）。市场指标
 *       值是全局数据，权重是用户级配置：快照以执行者的权重链计算；</li>
 *   <li>测试/未来用户触发的按需计算：显式传用户 id。</li>
 * </ul>
 *
 * <p><b>跳过语义</b>：指定交易日无 enriched 分区（未同步/非交易日）→ 空 Optional，
 * 不造数、不落盘；空市场（分区无行）同理。权重非法（不满足非负/和&gt;0）fail-closed
 * 抛 MKT-001，坏值不落盘、上一份好快照保留。
 */
@Component
public class MarketIndicatorsExe {

    /** 温度权重配置键（V9 注册；SettingController PUT /api/settings/user/{key} 用户级覆盖）。 */
    public static final String WEIGHTS_CONFIG_KEY = "market.temperature.weights";

    /**
     * 回看窗口分区数：ma60 预热需 59 根历史 + 流动性 20 日基线（惯例 60 分区；
     * 封顶于本地可用历史，不足时 ma/基线按口径出 null）。
     */
    public static final int HISTORY_WINDOW_DAYS = 60;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetMarketIndicatorsRepository marketRepository;
    private final SettingResolveQryExe settings;

    public MarketIndicatorsExe(ParquetEnrichedRepository enrichedRepository,
                               ParquetMarketIndicatorsRepository marketRepository,
                               SettingResolveQryExe settings) {
        this.enrichedRepository = enrichedRepository;
        this.marketRepository = marketRepository;
        this.settings = settings;
    }

    /** 盘后管道入口：对最新 enriched 分区日计算（无任何分区 → 空）。 */
    public Optional<ParquetMarketIndicatorsRepository.DatedIndicators> computeLatest(long userId) {
        List<LocalDate> partitions = enrichedRepository.partitionDatesDesc();
        return partitions.isEmpty()
                ? Optional.empty()
                : compute(partitions.get(0), userId);
    }

    /**
     * 计算并落盘指定交易日市场指标；无该日 enriched 分区或空市场 → 空 Optional。
     */
    public Optional<ParquetMarketIndicatorsRepository.DatedIndicators> compute(
            LocalDate tradeDate, long userId) {
        List<LocalDate> partitionsDesc = enrichedRepository.partitionDatesDesc();
        if (!partitionsDesc.contains(tradeDate)) {
            return Optional.empty();
        }
        List<EnrichedRow> todayRows = enrichedRepository.readPartitionAll(tradeDate);
        Double prevActiveIndex = marketRepository.readLatest(tradeDate.minusDays(1))
                .map(snapshot -> snapshot.indicators().activeMarketIndex())
                .orElse(null);
        TemperatureWeights weights = resolveWeights(userId);

        MarketIndicators indicators = MarketIndicatorsCalculator.compute(
                todayRows, readHistory(partitionsDesc, tradeDate), prevActiveIndex, weights);
        if (indicators.breadth().total() == 0) {
            return Optional.empty();
        }
        marketRepository.upsert(tradeDate, indicators);
        return Optional.of(new ParquetMarketIndicatorsRepository.DatedIndicators(
                tradeDate, indicators));
    }

    /** 严格早于 tradeDate 的最近 N 个 enriched 分区全行（升序拼接）。 */
    private List<EnrichedRow> readHistory(List<LocalDate> partitionsDesc, LocalDate tradeDate) {
        List<EnrichedRow> history = new ArrayList<>();
        int taken = 0;
        for (LocalDate date : partitionsDesc) {   // 新在前
            if (!date.isBefore(tradeDate)) {
                continue;
            }
            if (taken >= HISTORY_WINDOW_DAYS) {
                break;
            }
            taken++;
            history.addAll(enrichedRepository.readPartitionAll(date));
        }
        return history;
    }

    /** 配置链解析温度权重（注册表默认 → SYSTEM → 用户），JSON → 值对象 fail-closed。 */
    private TemperatureWeights resolveWeights(long userId) {
        SettingResolveQryExe.Resolved resolved = settings.resolve(userId, WEIGHTS_CONFIG_KEY);
        try {
            Map<String, Object> map =
                    JSON.readValue(resolved.value(), new TypeReference<Map<String, Object>>() {
                    });
            return TemperatureWeights.fromMap(map);
        } catch (IOException | IllegalArgumentException e) {
            throw new BizException("MKT-001",
                    "市场温度计权重配置不合法: " + resolved.value() + "（需四键非负数、和>0）");
        }
    }
}
