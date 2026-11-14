package com.cosine.stock.app.factor;

import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.domain.factor.CompiledFormula;
import com.cosine.stock.domain.factor.CustomFactorSpecs;
import com.cosine.stock.domain.factor.FactorDsl;
import com.cosine.stock.domain.factor.FactorDslError;
import com.cosine.stock.domain.factor.FactorMaterializer;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorTrialIc;
import com.cosine.stock.domain.strategy.StrategyBar;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeSet;

import org.springframework.stereotype.Component;

/**
 * 因子试算（票 M4-05，TSP POST /api/factors/trial 的 app 编排镜像）。
 *
 * <p>流程 = TSP api/factors.py trial_formula：编译（失败 → 400 结构化错误）→
 * enriched 装载（{@link ScreenerMarketView} 全市场窗口——票03 惯例，本仓最小
 * 实现）→ 面板构建（{@link FactorPanelBuilder}）→ 引用因子物化
 * （{@link FactorMaterializer}，与检验/评分同一补算路径）→ 缺列 fail-closed
 * （E013 + missing 清单 → 400）→ 求值 → {@link FactorTrialIc} 截面 Rank IC 摘要。
 *
 * <p><b>窗口边界（声明）</b>：复用票03 的 120 分区回看窗，预热超过窗长的公式
 * （momentum_120d/position_240d/distance_to_high_240d 等）输出全空，响应按
 * TSP 语义给 ok=true + message（提示预热窗口）；全量 warmup 预热归票 M4-07
 * FactorBacktestService。asset_type 参数路由求值资产面（checkpoint §三十九：
 * etf → kline_etf_enriched——ETF enriched 链 §三十五已通，旧「etf 数据面未建」
 * 表述勘误；缺省 stock）。
 */
@Component
public class FactorTrialExe {

    /** 试算结果（HTTP 状态 + 响应体；控制器直映，不经全局异常包装）。 */
    public record TrialOutcome(int status, Map<String, Object> body) {
    }

    private final ScreenerMarketView marketView;
    private final FactorRegistry registry;

    public FactorTrialExe(ScreenerMarketView marketView, FactorRegistry registry) {
        this.marketView = marketView;
        this.registry = registry;
    }

    /**
     * @param userId     当前登录用户（他用户自定义前缀引用 fail-closed 拒止）
     * @param formula    公式文本（已过控制器基础校验）
     * @param days       IC 截面数（20~120，TSP 同界）
     */
    public TrialOutcome trial(long userId, String formula, int days) {
        return trial(userId, formula, days, "stock");
    }

    /** 同上（asset_type 路由求值资产面，checkpoint §三十九；ScreenerMarketView
     * 双面路由 §三十六 已备）。 */
    public TrialOutcome trial(long userId, String formula, int days, String assetType) {
        CompiledFormula compiled = FactorDsl.compile(formula, registry);
        if (!compiled.ok()) {
            return badRequest(compiled);
        }
        TrialOutcome foreign = rejectForeignRefs(userId, compiled);
        if (foreign != null) {
            return foreign;
        }

        var latest = marketView.latestDate(assetType);
        if (latest.isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("detail", "当前数据目录无可用历史数据, 无法试算");
            return new TrialOutcome(400, body);
        }

        Map<String, List<StrategyBar>> windows =
                marketView.loadAllWindows(latest.get(), assetType);
        FactorMatrix matrix = FactorPanelBuilder.build(windows);
        if (matrix.rowCount() == 0) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("detail", "当前数据目录无可用历史数据, 无法试算");
            return new TrialOutcome(400, body);
        }

        matrix = FactorMaterializer.materialize(matrix, compiled.referencedFactors(), registry);
        TreeSet<String> missing = new TreeSet<>(compiled.missingColumns(matrix));
        if (!missing.isEmpty()) {
            Map<String, Object> error = new FactorDslError("E013",
                    "依赖列不可用: 面板缺少公式所需列", 0,
                    Map.of("missing", List.copyOf(missing))).toPayload();
            Map<String, Object> errors = new LinkedHashMap<>();
            errors.put("errors", List.of(error));
            return new TrialOutcome(400, errors);
        }

        double[] values = compiled.expression().eval(matrix);
        FactorTrialIc.TrialIcResult result = FactorTrialIc.compute(matrix, values, days);
        return new TrialOutcome(200, result.toPayload());
    }

    /** TSP HTTPException(400, {"errors": [...]}) 同形状。 */
    private static TrialOutcome badRequest(CompiledFormula compiled) {
        List<Object> errors = new ArrayList<>();
        compiled.errors().forEach(e -> errors.add(e.toPayload()));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("errors", errors);
        return new TrialOutcome(400, body);
    }

    /**
     * 他用户自定义因子引用拒止（编译后对引用面逐个属主校验——注册表共享下他用户
     * {@code u{digits}_} 前缀 id 编译可过，fail-closed 回「不支持的因子」不泄露
     * 存在性；内置因子与热列/面板列非注册因子不在检查面）。
     */
    private static TrialOutcome rejectForeignRefs(long userId, CompiledFormula compiled) {
        for (String ref : compiled.referencedFactors()) {
            OptionalLong owner = CustomFactorSpecs.ownUserIdOf(ref);
            if (owner.isPresent() && owner.getAsLong() != userId) {
                Map<String, Object> body = new LinkedHashMap<>();
                String message = "不支持的因子: " + ref;
                body.put("detail", message);
                body.put("message", message);
                return new TrialOutcome(400, body);
            }
        }
        return null;
    }
}
