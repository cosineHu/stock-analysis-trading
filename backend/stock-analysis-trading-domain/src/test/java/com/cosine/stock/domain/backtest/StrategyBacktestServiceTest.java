package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.backtest.CustomSignalLookup;
import com.cosine.stock.domain.indicator.DerivedIndicators;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.signal.SignalAiDefinition;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 策略回测编排核心单元证据：信号加载（逐日前缀窗口）→ 掩码合并 → 锁标志现算
 * （ST 5% 历史口径）→ META 截面评分回灌（checkpoint §三十；缺档 fail-closed 0）/
 * ma 参考列物化 → 矩阵 → 引擎双路径。
 * 策略注入面用 ma_golden_cross（指标值直接注入 bar，金叉/死叉日确定可控）。
 */
class StrategyBacktestServiceTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);
    private static final LocalDate D2 = LocalDate.of(2025, 6, 3);
    private static final LocalDate D3 = LocalDate.of(2025, 6, 4);
    private static final LocalDate D4 = LocalDate.of(2025, 6, 5);

    /** A.SZ：D3 金叉入场；B.SZ（ST 名称）：D3 死叉出场 + D4 触 5% 跌停。 */
    private static StrategyBacktestService.PanelData panelData() {
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        bars.put("A.SZ", List.of(
                bar("A.SZ", D1, 10.0, 10.2, 9.9, 10.0, 9.5, 10.0, 9.0, 1.0),
                bar("A.SZ", D2, 10.0, 10.7, 10.3, 10.5, 9.8, 10.0, 9.0, 1.0),
                bar("A.SZ", D3, 10.5, 11.2, 10.8, 11.0, 11.5, 10.0, 9.0, 2.0),
                bar("A.SZ", D4, 11.0, 11.7, 11.3, 11.55, 11.6, 10.2, 9.0, 1.0)));
        bars.put("B.SZ", List.of(
                bar("B.SZ", D1, 20.0, 20.3, 19.9, 20.0, 20.5, 20.0, 19.0, 1.0),
                bar("B.SZ", D2, 20.0, 20.1, 19.7, 19.8, 20.5, 20.0, 19.0, 1.0),
                bar("B.SZ", D3, 19.8, 19.9, 19.1, 19.0, 18.5, 19.0, 19.0, 1.0),
                bar("B.SZ", D4, 19.0, 19.0, 18.0, 18.0, 18.0, 19.0, 19.0, 1.0)));
        return new StrategyBacktestService.PanelData(bars,
                Map.of("A.SZ", "模拟A", "B.SZ", "ST乙"));
    }

    private static StrategyBar bar(String symbol, LocalDate date, double open, double high,
                                   double low, double close, double ma5, double ma20,
                                   double ma60, double volRatio5d) {
        EnrichedRow row = new EnrichedRow(symbol, date, open, high, low, close,
                1_000_000.0, null, close, high, low, null, 0, 0, null);
        TrendBasicIndicators trend = new TrendBasicIndicators(
                ma5, null, ma20, null, ma60, null, volRatio5d, null);
        return new StrategyBar(row, trend, null, null);
    }

    private static StrategyBacktestService.StrategyBacktestRequest request(
            StrategyBacktestService.Path path) {
        return StrategyBacktestService.StrategyBacktestRequest.builder()
                .data(panelData())
                .registry(StrategyRegistry.withBuiltinDefaults())
                .entryStrategies("ma_golden_cross")
                .exitStrategies("ma_golden_cross")
                .path(path)
                .build();
    }

    @Test
    void prepareMatrixMaterializesSignalsLocksScoreAndReference() {
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(request(
                StrategyBacktestService.Path.PORTFOLIO));
        // 轴：A.SZ=0 / B.SZ=1；行 0..3 = D1..D4
        assertThat(matrix.timeCount()).isEqualTo(4);
        assertThat(matrix.assetCount()).isEqualTo(2);
        // 金叉入场（close_t 无右移 → 留在信号行 D3）
        assertThat(matrix.entry(2, 0)).isTrue();
        assertThat(matrix.entrySignalTime(2, 0)).isEqualTo(2);
        assertThat(matrix.entrySignalId(matrix.entrySignalCode(2, 0)))
                .isEqualTo("signal_ma_golden_cross");
        // 死叉出场（B.SZ D3）
        assertThat(matrix.exit(2, 1)).isTrue();
        // 锁标志现算：B.SZ D4 = 19.0×0.95 - 容差内触 5% 跌停（ST 历史口径）；A 全程无触板
        assertThat(matrix.limitDownLocked(3, 1)).isTrue();
        assertThat(matrix.limitUpLocked(3, 1)).isFalse();
        assertThat(matrix.limitUpLocked(2, 0)).isFalse();
        assertThat(matrix.limitDownLocked(2, 0)).isFalse();
        // META 评分 fail-closed 0（momentum_20d 缺档 → 该行零分，checkpoint §三十）；
        // ma 参考列 = ma5 剔除当根收盘（#388 口径，float32 收敛）
        assertThat(matrix.score(2, 0)).isEqualTo(0.0);
        // D3: (5×11.5 − 11.0)/4 = 11.625
        assertThat(matrix.referencePrice(2, 0)).isEqualTo((double) (float) 11.625);
        // D1: (5×9.5 − 10.0)/4 = 9.375
        assertThat(matrix.referencePrice(0, 0)).isEqualTo((double) (float) 9.375);
        // 名称透传（矩阵名列 = instruments 名称表）
        assertThat(matrix.name(0)).isEqualTo("模拟A");
        assertThat(matrix.name(1)).isEqualTo("ST乙");
    }

    @Test
    void portfolioRunProducesTradeWithTEndExit() {
        SimResult result = StrategyBacktestService.run(request(StrategyBacktestService.Path.PORTFOLIO));
        assertThat(result.stats().error()).isNull();
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().getFirst();
        assertThat(trade.symbol()).isEqualTo("A.SZ");
        assertThat(trade.entryDate()).isEqualTo(D3);
        assertThat(trade.entryPrice()).isEqualTo(11.0);
        assertThat(trade.exitDate()).isEqualTo(D4);
        assertThat(trade.exitReason()).isEqualTo("end");
        // per-symbol 统计随默认选项装配（SimResult 接线验收）
        assertThat(result.perSymbolStats()).hasSize(1);
        assertThat(result.equityCurve()).hasSize(4);
    }

    @Test
    void independentRunCountsRawCandidatesFromMasks() {
        SimResult result = StrategyBacktestService.run(request(StrategyBacktestService.Path.INDEPENDENT));
        assertThat(result.stats().fullKind()).isEqualTo("candidate_execution");
        assertThat(result.stats().nCandidates()).isEqualTo(1L); // 掩码真值行数
        assertThat(result.trades()).hasSize(1);
    }

    @Test
    void paramOverridesFlowThroughSignalLoading() {
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("ma_golden_cross")
                        .exitStrategies("ma_golden_cross")
                        .params(Map.of("ma_golden_cross", StrategyParams.of(
                                StrategyRegistry.withBuiltinDefaults()
                                        .get("ma_golden_cross").paramsSchema(),
                                Map.of("vol_ratio_min", 5.0))))
                        .build();
        SimResult result = StrategyBacktestService.run(request);
        // 量比过滤（2.0 < 5.0）拒掉唯一入场 → 引擎空结果
        assertThat(result.stats().error()).isEqualTo("no data or no signals");
        assertThat(result.trades()).isEmpty();
    }

    @Test
    void unknownStrategyIdFailsClosed() {
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("not_a_strategy")
                        .build();
        assertThatThrownBy(() -> StrategyBacktestService.run(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not_a_strategy");
    }

    @Test
    void scoreGoesToFirstEntryListStrategy() {
        // 两个评分策略同日同评：entry 清单序首个评分胜，后位不覆写（port-trace 声明口径）
        BuiltinStrategy first = scoringStrategy("test_first", 5.0);
        BuiltinStrategy second = scoringStrategy("test_second", 9.0);
        StrategyBacktestService.StrategyBacktestRequest forward =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(StrategyRegistry.of(List.of(first, second)))
                        .entryStrategies("test_first", "test_second")
                        .build();
        // 末根 bar 为第 3 根（D3）时命中：两策略同日给出 entry+score
        assertThat(StrategyBacktestService.prepareMatrix(forward).score(2, 0)).isEqualTo(5.0);
        StrategyBacktestService.StrategyBacktestRequest reversed =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(StrategyRegistry.of(List.of(first, second)))
                        .entryStrategies("test_second", "test_first")
                        .build();
        assertThat(StrategyBacktestService.prepareMatrix(reversed).score(2, 0)).isEqualTo(9.0);
    }

    @Test
    void metaScoringFeedsPanelScoreWithOverrideDirections() {
        // META 截面评分回灌（checkpoint §三十；上游回测链 scoring=effective_scoring
        // (meta.scoring, overrides) 同语义）：X.SZ / Y.SZ D3 双双金叉（ma5 上穿
        // ma20 + 量比 ≥1.2 + close > ma60），截面三字段 X 全最大 → 100、Y 全最小
        // → 0（种子权重 {0.5,0.3,0.2} 对全同向截面不敏感——向量稳健）
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        bars.put("X.SZ", List.of(
                scoredBar("X.SZ", D1, 9.5, 10.0, 10.0, 11.0, 1.0, 1.0, 0.01),
                scoredBar("X.SZ", D2, 9.8, 10.0, 10.0, 11.0, 2.0, 1.0, 0.02),
                scoredBar("X.SZ", D3, 11.5, 10.0, 10.0, 11.0, 2.0, 5.0, 0.10)));
        bars.put("Y.SZ", List.of(
                scoredBar("Y.SZ", D1, 19.5, 20.0, 19.0, 21.0, 1.0, 1.0, 0.005),
                scoredBar("Y.SZ", D2, 19.8, 20.0, 19.0, 21.0, 1.5, 1.0, 0.008),
                scoredBar("Y.SZ", D3, 21.5, 20.0, 19.0, 21.0, 1.5, 2.0, 0.02)));
        StrategyBacktestService.StrategyBacktestRequest base =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(new StrategyBacktestService.PanelData(bars, Map.of()))
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("ma_golden_cross")
                        .exitStrategies("ma_golden_cross")
                        .build();
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(base);
        assertThat(matrix.entry(2, 0)).isTrue();
        assertThat(matrix.entry(2, 1)).isTrue();
        assertThat(matrix.score(2, 0)).isEqualTo((double) (float) 100.0);
        assertThat(matrix.score(2, 1)).isEqualTo(0.0);

        // directions=low 覆盖档（scoringOverrides → effective_scoring_directions）
        // 全字段翻转 → 0/100 互换
        StrategyBacktestService.StrategyBacktestRequest flipped =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(new StrategyBacktestService.PanelData(bars, Map.of()))
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("ma_golden_cross")
                        .exitStrategies("ma_golden_cross")
                        .scoringOverrides(Map.of("ma_golden_cross", Map.of(
                                "scoring_directions", Map.of("momentum_20d", "low",
                                        "vol_ratio_5d", "low", "change_pct", "low"))))
                        .build();
        MarketMatrix flippedMatrix = StrategyBacktestService.prepareMatrix(flipped);
        assertThat(flippedMatrix.score(2, 0)).isEqualTo(0.0);
        assertThat(flippedMatrix.score(2, 1)).isEqualTo((double) (float) 100.0);
    }

    /** 评分向量 bar：ma5/ma20/ma60 + close + 量比/涨幅（趋势族）+ momentum_20d（衍生族）。 */
    private static StrategyBar scoredBar(String symbol, LocalDate date, double ma5, double ma20,
                                         double ma60, double close, double volRatio,
                                         double changePct, double momentum20d) {
        EnrichedRow row = new EnrichedRow(symbol, date, close - 0.1, close + 0.2, close - 0.3,
                close, 1_000_000.0, null, close, close + 0.2, close - 0.3, null, 0, 0, null);
        TrendBasicIndicators trend = new TrendBasicIndicators(
                ma5, null, ma20, null, ma60, null, volRatio, changePct);
        DerivedIndicators derived = new DerivedIndicators(null, null, momentum20d,
                null, null, null, null, null, null, null, null, null, null, null, null,
                null);
        return new StrategyBar(row, trend, null, derived);
    }

    @Test
    void duplicateDateSymbolBarsFailClosed() {
        // 同 (date, symbol) 重复行在编排层拒重（不得到矩阵构建期才炸——静默覆盖会产错果不报错）
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        bars.put("A.SZ", List.of(
                bar("A.SZ", D1, 10.0, 10.2, 9.9, 10.0, 9.5, 10.0, 9.0, 1.0),
                bar("A.SZ", D1, 10.1, 10.3, 10.0, 10.1, 9.5, 10.0, 9.0, 1.0)));
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(new StrategyBacktestService.PanelData(bars, Map.of()))
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .build();
        assertThatThrownBy(() -> StrategyBacktestService.prepareMatrix(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate");
    }

    @Test
    void nullInstrumentNamesNormalizedToEmpty() {
        // instruments 名称表 null 值（Fixtures.instrumentNames 可产出）归一空串，不 NPE
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        bars.put("A.SZ", List.of(
                bar("A.SZ", D1, 10.0, 10.2, 9.9, 10.0, 9.5, 10.0, 9.0, 1.0),
                bar("A.SZ", D2, 10.0, 10.7, 10.3, 10.5, 9.8, 10.0, 9.0, 1.0)));
        Map<String, String> names = new HashMap<>();
        names.put("A.SZ", null);
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(new StrategyBacktestService.PanelData(bars, names))
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .build();
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(request);
        assertThat(matrix.name(0)).isEmpty();
    }

    @Test
    void exitOnlyStrategiesContributeExitSignalsOnly() {
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .exitStrategies("ma_golden_cross")
                        .build();
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(request);
        // B.SZ D3 死叉进出场列；入场列全 false（exit-only 策略不贡献 entry）
        assertThat(matrix.exit(2, 1)).isTrue();
        for (int t = 0; t < matrix.timeCount(); t++) {
            assertThat(matrix.entry(t, 0)).isFalse();
            assertThat(matrix.entry(t, 1)).isFalse();
        }
    }

    // ── 模拟域 range（票 03：TSP formal_range 预热段排除参数位） ────── */

    @Test
    void rangeExcludesWarmupRowsButKeepsWarmupSignalEvaluation() {
        // range [D2, D4]：D1 为预热段（指标/信号窗口评估输入），模拟域只含 D2..D4——
        // 信号在全量面板评估后过滤（TSP formal_range → sim_range 语义）
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("ma_golden_cross")
                        .exitStrategies("ma_golden_cross")
                        .range(new StrategyBacktestService.Range(D2, D4))
                        .build();
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(request);
        assertThat(matrix.timeCount()).isEqualTo(3);
        assertThat(matrix.timestampLabel(0)).isEqualTo(D2.toString());
        // 金叉日 D3 保留（其前缀窗口评估含 D1 预热 bar——range 只滤模拟域不截信号窗）
        assertThat(matrix.entry(1, 0)).isTrue();
        SimResult result = StrategyBacktestService.run(request);
        assertThat(result.equityCurve()).hasSize(3);
        assertThat(result.trades()).hasSize(1);
        assertThat(result.trades().getFirst().entryDate()).isEqualTo(D3);
        assertThat(result.trades().getFirst().exitDate()).isEqualTo(D4);
    }

    @Test
    void rangeOutsideSignalDayProducesNoTrades() {
        // range [D1, D2]：金叉日 D3 在模拟域外 → 域内无入场 → 引擎空结果
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("ma_golden_cross")
                        .exitStrategies("ma_golden_cross")
                        .range(new StrategyBacktestService.Range(D1, D2))
                        .build();
        SimResult result = StrategyBacktestService.run(request);
        assertThat(result.stats().error()).isEqualTo("no data or no signals");
        assertThat(result.trades()).isEmpty();
        assertThat(StrategyBacktestService.prepareMatrix(request).timeCount()).isEqualTo(2);
    }

    @Test
    void rangeRejectsInvalidBounds() {
        assertThatThrownBy(() -> new StrategyBacktestService.Range(null, D2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("range bounds are required");
        assertThatThrownBy(() -> new StrategyBacktestService.Range(D3, D2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("range end before start");
    }

    /** 测试双：末根 bar 为窗口第 3 根时全标的命中并评分（两策略同日同评的受控面）。 */
    private static BuiltinStrategy scoringStrategy(String id, double score) {
        return new BuiltinStrategy() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String name() {
                return id;
            }

            @Override
            public String description() {
                return id;
            }

            @Override
            public List<StrategyParam> paramsSchema() {
                return List.of();
            }

            @Override
            public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
                return window.size() == 3
                        ? StrategySignal.scored(true, false, score)
                        : StrategySignal.none();
            }
        };
    }

    @Test
    void customSignalEntryResolvesViaLookupAndEvaluates() {
        // csg_ 信号（checkpoint §二十一）：声明式定义逐窗口求值进 entry 掩码——
        // 专用面板价域分离（A 双位价 vs B 个位价），close > 10.9 仅 A.SZ D3/D4
        // 命中（B 全程个位价）；D3 入场（末根命中无持仓时间不入）
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        bars.put("A.SZ", List.of(
                bar("A.SZ", D1, 10.0, 10.2, 9.9, 10.0, 9.5, 10.0, 9.0, 1.0),
                bar("A.SZ", D2, 10.0, 10.7, 10.3, 10.5, 9.8, 10.0, 9.0, 1.0),
                bar("A.SZ", D3, 10.5, 11.2, 10.8, 11.0, 11.5, 10.0, 9.0, 2.0),
                bar("A.SZ", D4, 11.0, 11.7, 11.3, 11.55, 11.6, 10.2, 9.0, 1.0)));
        bars.put("B.SZ", List.of(
                bar("B.SZ", D1, 2.0, 2.1, 1.9, 2.0, 2.0, 2.0, 2.0, 1.0),
                bar("B.SZ", D2, 2.0, 2.1, 1.9, 2.1, 2.0, 2.0, 2.0, 1.0),
                bar("B.SZ", D3, 2.1, 2.2, 2.0, 2.0, 2.1, 2.0, 2.0, 1.0),
                bar("B.SZ", D4, 2.0, 2.2, 1.9, 2.2, 2.1, 2.0, 2.0, 1.0)));
        StrategyBacktestService.PanelData panel =
                new StrategyBacktestService.PanelData(bars,
                        Map.of("A.SZ", "模拟A", "B.SZ", "低价乙"));
        SignalAiDefinition.Definition definition = new SignalAiDefinition.Definition("高价",
                List.of(new SignalAiDefinition.Condition("close", ">", "10.9", 0, 0)));
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panel)
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("csg_high")
                        .exitStrategies()
                        .path(StrategyBacktestService.Path.PORTFOLIO)
                        .customSignalLookup(id -> id.equals("csg_high")
                                ? new CustomSignalLookup.CustomSignal("high", "entry", definition)
                                : null)
                        .build();
        SimResult result = StrategyBacktestService.run(request);
        assertThat(result.stats().error()).isNull();
        // D3 入场（close_t 当根），D4 窗口末日 end 收——单笔交易
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().getFirst();
        assertThat(trade.symbol()).isEqualTo("A.SZ");
        assertThat(trade.entryDate()).isEqualTo(D3);
        assertThat(trade.exitReason()).isEqualTo("end");
        assertThat(trade.entrySignalId()).isEqualTo("csg_high");
    }

    @Test
    void customSignalUnknownIdFailsClosed() {
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("csg_missing")
                        .exitStrategies()
                        .path(StrategyBacktestService.Path.PORTFOLIO)
                        .customSignalLookup(id -> null)
                        .build();
        assertThat(org.assertj.core.api.Assertions.catchThrowable(
                () -> StrategyBacktestService.run(request)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("csg_missing");
    }
}
