package com.cosine.stock.app.mining;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.MiningErrors;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 挖掘数据面就绪度（票 M4.5-05②；TSP {@code mining_preflight.py}
 * {@code mining_availability}/{@code enriched_partition_dates} Java 镜像）——
 * enriched 分区如实盘点（本仓无 regime 面，require_regime 恒 false 声明，
 * 可用性只由分区数与嵌套折需求判定）。
 *
 * <ul>
 *   <li><b>折需求常量</b>（TSP NestedValidationConfig；ADR-0007 sidecar 内
 *       vendored 原码为准，本类为 Java 侧声明面）：exploratory
 *       outer_train=126/outer_test=63/outer_step=63/purge=30 → 单折需求
 *       126+30+63=<b>219</b> 根 bar、required_outer_folds=1；balanced
 *       504/126/63/purge=30 → 3 折 504+30+126+2×63=<b>786</b>；strict
 *       756/126/126/purge=30 → 3 折 756+30+126+2×126=<b>1164</b>（工单
 *       786 为 balanced 值笔误——availability 是如实面，与 sidecar vendored
 *       真实执行参数一致）；</li>
 *   <li><b>分区枚举</b>：{@code DATA_DIR/<enriched目录>} 下 {@code date=*}
 *       分区目录 + {@code part.parquet} 存在性列举（TSP enriched_partition_dates
 *       同款——仅计含 part.parquet 的分区，损坏/半写分区目录不计入；
 *       ParquetEnrichedRepository 的
 *       {@code partitionDatesDesc()} 不做 part.parquet 存在性过滤，故本类
 *       就地列举）。目录名对齐 TSP {@code enriched_dirname}：etf 走
 *       {@code kline_etf_enriched}，其余 {@code kline_daily_enriched}；</li>
 *   <li><b>输出</b>：TSP MiningAvailability.to_dict() 同形（日期 ISO 字符串或
 *       null）；nested_fold_count = 0（bars &lt; 单折需求）否则
 *       {@code 1 + (bars-单折需求) // outer_step}；</li>
 *   <li><b>校验</b>：asset_type ∉ {stock,etf} 或 start &gt; end → 400
 *       {@link MiningErrors#PARAM_INVALID}（fail-closed，TSP ValueError 同语义）。</li>
 * </ul>
 */
@Component
public class MiningAvailabilityExe {

    /** exploratory 折配置（NestedValidationConfig.exploratory() 子集）。 */
    private static final ValidationSpec EXPLORATORY = new ValidationSpec(126, 63, 63, 30, 1);
    /** balanced 折配置（NestedValidationConfig 缺省值子集）。 */
    private static final ValidationSpec BALANCED = new ValidationSpec(504, 126, 63, 30, 3);
    /** strict 折配置（NestedValidationConfig.strict()：756/126/126 → 1164）。 */
    private static final ValidationSpec STRICT = new ValidationSpec(756, 126, 126, 30, 3);

    private static final Set<String> ASSET_TYPES = Set.of("stock", "etf");

    private final MiningDataPlane dataPlane;

    public MiningAvailabilityExe(MiningDataPlane dataPlane) {
        this.dataPlane = dataPlane;
    }

    /**
     * 可用性盘点：enriched 分区数（区间内）对照档位折需求，如实给出 eligible /
     * 建议起点（不足时 suggested_start = null——不补零、不虚构，票03 口径）。
     *
     * @param assetType     stock/etf
     * @param budgetProfile exploratory/balanced/strict
     * @param start         区间起点（null = 不设下界）
     * @param end           区间终点（null = 不设上界）
     * @return TSP MiningAvailability.to_dict() 同形 Map
     */
    public Map<String, Object> availability(String assetType, String budgetProfile,
                                            LocalDate start, LocalDate end) {
        if (assetType == null || !ASSET_TYPES.contains(assetType)) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "asset_type 必须为 stock 或 etf: "
                            + SafeEcho.sanitize(String.valueOf(assetType)));
        }
        if (budgetProfile == null || (!"exploratory".equals(budgetProfile)
                && !"balanced".equals(budgetProfile) && !"strict".equals(budgetProfile))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "未知预算档位: " + SafeEcho.sanitize(String.valueOf(budgetProfile)));
        }
        if (start != null && end != null && start.isAfter(end)) {
            throw new BizException(MiningErrors.PARAM_INVALID, "start 必须不晚于 end");
        }
        ValidationSpec spec = switch (budgetProfile) {
                case "exploratory" -> EXPLORATORY;
                case "strict" -> STRICT;
                default -> BALANCED;
            };
        int requiredBars = requiredBars(spec, spec.requiredOuterFolds());

        List<LocalDate> allDates = enrichedPartitionDates(assetType);
        List<LocalDate> scoped = allDates.stream()
                .filter(date -> (start == null || !date.isBefore(start))
                        && (end == null || !date.isAfter(end)))
                .toList();
        List<LocalDate> datesThroughEnd = allDates.stream()
                .filter(date -> end == null || !date.isAfter(end))
                .toList();
        LocalDate suggestedStart = datesThroughEnd.size() >= requiredBars
                ? datesThroughEnd.get(datesThroughEnd.size() - requiredBars)
                : null;
        int tradingBars = scoped.size();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asset_type", assetType);
        out.put("budget_profile", budgetProfile);
        out.put("trading_bars", tradingBars);
        out.put("required_bars", requiredBars);
        out.put("outer_folds", nestedFoldCount(tradingBars, spec));
        out.put("required_outer_folds", spec.requiredOuterFolds());
        out.put("eligible", tradingBars >= requiredBars);
        out.put("available_start", iso(first(allDates)));
        out.put("available_end", iso(last(allDates)));
        out.put("effective_start", iso(first(scoped)));
        out.put("effective_end", iso(last(scoped)));
        out.put("suggested_start", iso(suggestedStart));
        return out;
    }

    // ─────────────────────────────────────────────── 折需求纯逻辑（可测面）

    /**
     * 提交前 fail-closed 预检（TSP {@code require_mining_availability} 同款）：
     * 档位折需求不足 → 400 {@link MiningErrors#DATA_UNAVAILABLE} + 上游同款
     * 英文措辞（请求级拒绝，不创建注定失败的 run）。
     */
    public void requireEligible(String assetType, String budgetProfile,
                                LocalDate start, LocalDate end) {
        Map<String, Object> availability = availability(assetType, budgetProfile, start, end);
        if (Boolean.TRUE.equals(availability.get("eligible"))) {
            return;
        }
        String effectiveRange = availability.get("effective_start") == null
                ? "contains no enriched data"
                : availability.get("effective_start") + " to " + availability.get("effective_end");
        int requiredOuterFolds = (Integer) availability.get("required_outer_folds");
        String foldLabel = requiredOuterFolds == 1 ? "outer fold" : "outer folds";
        throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                budgetProfile + " mining requires at least " + availability.get("required_bars")
                        + " enriched trading bars for " + requiredOuterFolds + " " + foldLabel
                        + "; effective range " + effectiveRange + " has "
                        + availability.get("trading_bars"));
    }

    /**
     * 单档折配置（TSP NestedValidationConfig 的 outer 面子集 + 档位需求折数）。
     */
    record ValidationSpec(int outerTrainBars, int outerTestBars, int outerStepBars,
                          int purgeBars, int requiredOuterFolds) {
    }

    /**
     * 嵌套验证总 bar 需求（TSP required_trading_bars：单折 = train+purge+test，
     * 多折每加一折外推一个 step）。
     */
    static int requiredBars(ValidationSpec spec, int outerFolds) {
        if (outerFolds <= 0) {
            throw new IllegalArgumentException("outer_folds must be positive");
        }
        return spec.outerTrainBars() + spec.purgeBars() + spec.outerTestBars()
                + (outerFolds - 1) * spec.outerStepBars();
    }

    /** 可切出折数（TSP nested_fold_count：不足单折 → 0，否则 1+(余量//step)）。 */
    static int nestedFoldCount(int tradingBars, ValidationSpec spec) {
        if (tradingBars < 0) {
            throw new IllegalArgumentException("trading_bars must not be negative");
        }
        int oneFoldBars = requiredBars(spec, 1);
        if (tradingBars < oneFoldBars) {
            return 0;
        }
        return 1 + (tradingBars - oneFoldBars) / spec.outerStepBars();
    }

    // ─────────────────────────────────────────────── 分区枚举（TSP 同款目录面）

    /**
     * enriched 分区日期升序（仅计含 part.parquet 的分区；目录名不可解析的
     * 分区跳过——TSP enriched_partition_dates 同语义）。
     */
    private List<LocalDate> enrichedPartitionDates(String assetType) {
        Path root = dataPlane.dataDir().resolve(enrichedDirname(assetType));
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(root)) {
            List<LocalDate> dates = new ArrayList<>();
            stream.filter(partition -> partition.getFileName().toString().startsWith("date="))
                    .filter(partition -> Files.isRegularFile(partition.resolve("part.parquet")))
                    .map(partition -> parsePartitionDate(partition.getFileName().toString()))
                    .filter(Objects::nonNull)
                    .sorted()
                    .forEach(dates::add);
            return List.copyOf(dates);
        } catch (IOException e) {
            throw new IllegalStateException("failed to list " + root, e);
        }
    }

    /** asset_type → enriched parquet 目录名（TSP enriched_dirname 逐字对齐）。 */
    static String enrichedDirname(String assetType) {
        return "etf".equals(assetType) ? "kline_etf_enriched" : "kline_daily_enriched";
    }

    /** {@code date=YYYY-MM-DD} → LocalDate（不可解析 → null 跳过，不炸盘点面）。 */
    private static LocalDate parsePartitionDate(String dirName) {
        try {
            return LocalDate.parse(dirName.substring("date=".length()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static LocalDate first(List<LocalDate> dates) {
        return dates.isEmpty() ? null : dates.getFirst();
    }

    private static LocalDate last(List<LocalDate> dates) {
        return dates.isEmpty() ? null : dates.getLast();
    }

    private static String iso(LocalDate date) {
        return date == null ? null : date.toString();
    }
}
