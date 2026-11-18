package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.regime.RegimeBuilderExe;
import com.cosine.stock.app.regime.RegimeStrategyRouter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 市场环境（regime）API 面（REGIME 族真做；TSP api/regime.py 同构）：
 * /latest（最新一日）+ /history（时序查询，窗口/最近 N 天双模式）+
 * /states（状态分布统计）+ /phases（情绪周期阶段段）+ /recompute（手动重算，
 * 全量或区间）。计算面见 {@link RegimeBuilderExe}（诚实边界：index_pct 恒 0、
 * 无 ST 剔除、主线面未接入——{@link CapabilityGapsTspController} 的
 * REGIME-ML-001 拒面保留）。
 */
@RestController
@RequestMapping("/api/regime")
public class RegimeTspController {

    private final RegimeBuilderExe regimeBuilderExe;
    private final RegimeStrategyRouter regimeStrategyRouter;

    public RegimeTspController(RegimeBuilderExe regimeBuilderExe,
                               RegimeStrategyRouter regimeStrategyRouter) {
        this.regimeBuilderExe = regimeBuilderExe;
        this.regimeStrategyRouter = regimeStrategyRouter;
    }

    /**
     * GET /latest：最新一日环境（轻量；空历史 {row:null} 上游同形）。
     * M12-P1：载荷附加 {@code suggested_strategies}——当前阶段经
     * RegimeStrategyRouter 确定性映射到 DSA 分析框架（market_regimes 标签
     * 命中；轻量行无 instructions 全文，详情走 /api/analysis-strategies/{name}）。
     * row=null（空历史）/未知 phase → 空表（不猜）。
     */
    @GetMapping("/latest")
    public Map<String, Object> latest() {
        Map<String, Object> out = new LinkedHashMap<>(regimeBuilderExe.latestQuery());
        String phase = null;
        if (out.get("row") instanceof Map<?, ?> row && row.get("phase") != null) {
            phase = String.valueOf(row.get("phase"));
        }
        out.put("suggested_strategies", phase == null
                ? List.of() : regimeStrategyRouter.suggestRows(phase));
        return out;
    }

    /** GET /history：历史环境时序。limit 仅在「最近 N 天」模式（未传 start/end）生效。 */
    @GetMapping("/history")
    public Map<String, Object> history(@RequestParam(required = false) LocalDate start,
                                       @RequestParam(required = false) LocalDate end,
                                       @RequestParam(defaultValue = "120") int limit) {
        requireWithin(limit, 1, 1000, "limit");
        return regimeBuilderExe.historyQuery(start, end, limit);
    }

    /** GET /states：状态分布统计（各状态天数/占比，默认最近 60 日）。 */
    @GetMapping("/states")
    public Map<String, Object> states(@RequestParam(defaultValue = "60") int days) {
        requireWithin(days, 1, 1000, "days");
        return regimeBuilderExe.statesQuery(days);
    }

    /** GET /phases：情绪周期阶段段列表（连续同阶段合段 + 段内均值指标）。 */
    @GetMapping("/phases")
    public Map<String, Object> phases(@RequestParam(required = false) LocalDate start,
                                      @RequestParam(required = false) LocalDate end) {
        return regimeBuilderExe.phasesQuery(start, end);
    }

    /**
     * POST /recompute：手动触发重算（全量或指定区间）。不传 start = 从最早分区
     * 强制全量重算（上游同语义——与管道增量补差不同，面向「我要重新算一遍」）。
     */
    @PostMapping("/recompute")
    public Map<String, Object> recompute(@RequestParam(required = false) LocalDate start,
                                         @RequestParam(required = false) LocalDate end) {
        return regimeBuilderExe.recompute(start, end);
    }

    private static void requireWithin(int value, int min, int max, String name) {
        if (value < min || value > max) {
            throw new BizException("REGIME-001", name + " 须在 " + min + ".." + max + ": " + value);
        }
    }
}
