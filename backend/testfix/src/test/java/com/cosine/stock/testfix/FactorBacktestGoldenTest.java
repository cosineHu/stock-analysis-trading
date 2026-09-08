package com.cosine.stock.testfix;

import com.cosine.stock.domain.factor.FactorBacktestService;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M4-07 实逻辑 golden：因子检验服务（{@link FactorBacktestService}）对拍
 * vendored TSP {@code app/backtest/factor.py} 静态管线真跑产物
 * （factor-backtest-golden.json，生成脚本
 * {@code scripts/testfix/generate_factor_backtest_golden.py}，baseline
 * e9359c4fa77e）。生成器调用序严格复刻 _evaluate_panel（全部经上游
 * staticmethod），期望面逐层：
 * <ul>
 *   <li><b>IC 面</b>：日 IC 序列（未舍入原始值）+ ic_mean/ic_std/ir/胜率；</li>
 *   <li><b>年度/衰减</b>：yearly_ic（mean/ir/win_rate/n_dates）+ ic_decay
 *       （horizon 1/3/5 mean/n_dates）；</li>
 *   <li><b>分层</b>：分组净值全格（含并列秩不拆组/缺组日补 0）+ 分组统计
 *       （年化/回撤/夏普/胜率）+ 换手率；</li>
 *   <li><b>多空</b>：理论多空净值全行 + stats（total/回撤/夏普/两腿标签）；</li>
 *   <li><b>覆盖面</b>：coverage/n_symbols/n_dates。</li>
 * </ul>
 * 三套配置：daily/equal（94 IC 日）、weekly/factor_weight（含佣金/印花税/滑点
 * 全成本面）、monthly/equal（调仓期收益路径）。数值 NaN≡null 等价 +
 * 相对容差 1e-9。
 */
class FactorBacktestGoldenTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double TOLERANCE = 1e-9;
    private static final double ABS_FLOOR = 1e-12;

    static JsonNode golden;
    static FactorMatrix panel;
    static double[] factorValues;
    static String factorColumn;

    @BeforeAll
    static void load() throws Exception {
        golden = JSON.readTree(
                FactorBacktestGoldenTest.class.getResource("/factors/factor-backtest-golden.json"));
        JsonNode p = golden.path("panel");
        List<String> symbols = new ArrayList<>();
        List<LocalDate> dates = new ArrayList<>();
        for (JsonNode s : p.path("symbols")) {
            symbols.add(s.asText());
        }
        for (JsonNode d : p.path("dates")) {
            dates.add(LocalDate.parse(d.asText()));
        }
        Map<String, double[]> columns = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = p.path("columns").fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            double[] values = new double[symbols.size()];
            for (int i = 0; i < values.length; i++) {
                JsonNode v = e.getValue().get(i);
                values[i] = v == null || v.isNull() ? Double.NaN : v.asDouble();
            }
            columns.put(e.getKey(), values);
        }
        panel = FactorMatrix.of(symbols, dates, columns);
        // 因子列 = config.factor_name（用例统一 f_mom_5，已作为面板列 dump）
        factorColumn = golden.path("cases").get(0).path("config").path("factor_name").asText();
        factorValues = panel.column(factorColumn);
        assertThat(factorValues).isNotNull();
    }

    @Test
    void allCasesMatchTspPipeline() {
        int caseIndex = 0;
        for (JsonNode expected : golden.path("cases")) {
            assertCase(expected, caseIndex++);
        }
        assertThat(caseIndex).isEqualTo(3);
    }

    private static void assertCase(JsonNode expected, int caseIndex) {
        JsonNode configNode = expected.path("config");
        FactorBacktestService.EvalConfig config = new FactorBacktestService.EvalConfig(
                configNode.path("factor_name").asText(),
                configNode.hasNonNull("symbols") ? listOfStrings(configNode.path("symbols")) : null,
                LocalDate.parse(configNode.path("start").asText()),
                LocalDate.parse(configNode.path("end").asText()),
                configNode.path("n_groups").asInt(),
                configNode.path("rebalance").asText(),
                configNode.path("weight").asText(),
                configNode.path("fees_pct").asDouble(),
                configNode.path("slippage_bps").asDouble(),
                configNode.path("asset_type").asText(),
                optDouble(configNode.path("commission_pct")),
                optDouble(configNode.path("stamp_tax_pct")));
        List<LocalDate> tradingDates = new ArrayList<>();
        expected.path("trading_dates").forEach(d -> tradingDates.add(LocalDate.parse(d.asText())));

        FactorBacktestService.FactorEvalResult actual =
                FactorBacktestService.evaluate(panel, factorValues, config, tradingDates);

        String at = "case" + caseIndex;
        assertThat(actual.error()).as("%s error", at).isNull();

        // 覆盖面
        mismatched(at + ".coverage", expected.path("coverage"), actual.coverage());
        assertThat(actual.nSymbols()).as("%s n_symbols", at)
                .isEqualTo(expected.path("n_symbols").asInt());
        assertThat(actual.nDates()).as("%s n_dates", at)
                .isEqualTo(expected.path("n_dates").asInt());

        // IC 序列（原始值）+ 汇总统计（舍入值）
        JsonNode icSeries = expected.path("ic_series");
        assertThat(actual.icSeries()).hasSize(icSeries.size());
        for (int i = 0; i < actual.icSeries().size(); i++) {
            JsonNode point = icSeries.get(i);
            assertThat(actual.icSeries().get(i).date().toString())
                    .as("%s ic[%d].date", at, i).isEqualTo(point.path("date").asText());
            mismatched(at + ".ic[" + i + "]", point.path("ic"), actual.icSeries().get(i).ic());
        }
        JsonNode stats = expected.path("stats");
        mismatched(at + ".ic_mean", stats.path("ic_mean"), actual.icMean());
        mismatched(at + ".ic_std", stats.path("ic_std"), actual.icStd());
        mismatched(at + ".ir", stats.path("ir"), actual.ir());
        mismatched(at + ".ic_win_rate", stats.path("ic_win_rate"), actual.icWinRate());

        // 年度 IC / IC 衰减
        JsonNode yearly = expected.path("yearly_ic");
        assertThat(actual.yearlyIc()).hasSize(yearly.size());
        for (int i = 0; i < actual.yearlyIc().size(); i++) {
            JsonNode y = yearly.get(i);
            FactorBacktestService.YearlyIc a = actual.yearlyIc().get(i);
            assertThat(a.year()).as("%s yearly[%d].year", at, i).isEqualTo(y.path("year").asInt());
            mismatched(at + ".yearly[" + i + "].ic_mean", y.path("ic_mean"), a.icMean());
            mismatched(at + ".yearly[" + i + "].ir", y.path("ir"), a.ir());
            mismatched(at + ".yearly[" + i + "].win_rate", y.path("win_rate"), a.winRate());
            assertThat(a.nDates()).as("%s yearly[%d].n_dates", at, i)
                    .isEqualTo(y.path("n_dates").asInt());
        }
        JsonNode decay = expected.path("ic_decay");
        assertThat(actual.icDecay()).hasSize(decay.size());
        for (int i = 0; i < actual.icDecay().size(); i++) {
            JsonNode d = decay.get(i);
            FactorBacktestService.IcDecay a = actual.icDecay().get(i);
            assertThat(a.horizon()).as("%s decay[%d].horizon", at, i)
                    .isEqualTo(d.path("horizon").asInt());
            mismatched(at + ".decay[" + i + "].ic_mean", d.path("ic_mean"), a.icMean());
            assertThat(a.nDates()).as("%s decay[%d].n_dates", at, i)
                    .isEqualTo(d.path("n_dates").asInt());
        }

        // 分组净值全格
        JsonNode groupNav = expected.path("group_nav");
        assertThat(actual.groupNav()).hasSize(groupNav.size());
        for (int i = 0; i < actual.groupNav().size(); i++) {
            JsonNode row = groupNav.get(i);
            FactorBacktestService.NavPoint point = actual.groupNav().get(i);
            assertThat(point.date().toString()).as("%s nav[%d].date", at, i)
                    .isEqualTo(row.path("date").asText());
            Iterator<Map.Entry<String, JsonNode>> groups = row.fields();
            while (groups.hasNext()) {
                Map.Entry<String, JsonNode> e = groups.next();
                if (e.getKey().equals("date")) {
                    continue;
                }
                assertThat(point.groups()).containsKey(e.getKey());
                mismatched(at + ".nav[" + i + "]." + e.getKey(), e.getValue(),
                        point.groups().get(e.getKey()));
            }
        }

        // 分组统计
        JsonNode groupStats = expected.path("group_stats");
        assertThat(actual.groupStats()).hasSize(groupStats.size());
        for (int i = 0; i < actual.groupStats().size(); i++) {
            JsonNode s = groupStats.get(i);
            FactorBacktestService.GroupStat a = actual.groupStats().get(i);
            assertThat(a.group()).as("%s gstat[%d].group", at, i).isEqualTo(s.path("group").asInt());
            assertThat(a.label()).as("%s gstat[%d].label", at, i).isEqualTo(s.path("label").asText());
            mismatched(at + ".gstat[" + i + "].total_return", s.path("total_return"), a.totalReturn());
            mismatched(at + ".gstat[" + i + "].annual_return", s.path("annual_return"), a.annualReturn());
            mismatched(at + ".gstat[" + i + "].max_drawdown", s.path("max_drawdown"), a.maxDrawdown());
            mismatched(at + ".gstat[" + i + "].sharpe", s.path("sharpe"), a.sharpe());
            mismatched(at + ".gstat[" + i + "].win_rate", s.path("win_rate"), a.winRate());
        }

        // 换手率
        mismatched(at + ".turnover", expected.path("turnover"), actual.turnover());

        // 多空净值 + stats
        JsonNode lsNav = expected.path("long_short_nav");
        assertThat(actual.longShortNav()).hasSize(lsNav.size());
        for (int i = 0; i < actual.longShortNav().size(); i++) {
            JsonNode row = lsNav.get(i);
            FactorBacktestService.LongShortNavPoint point = actual.longShortNav().get(i);
            assertThat(point.date().toString()).as("%s ls[%d].date", at, i)
                    .isEqualTo(row.path("date").asText());
            mismatched(at + ".ls[" + i + "].value", row.path("value"), point.value());
        }
        JsonNode lsStats = expected.path("long_short_stats");
        FactorBacktestService.LongShortStats ls = actual.longShortStats();
        if (lsStats.isObject() && lsStats.size() > 0) {
            assertThat(ls).as("%s ls_stats 非空", at).isNotNull();
            mismatched(at + ".ls.total_return", lsStats.path("total_return"), ls.totalReturn());
            mismatched(at + ".ls.max_drawdown", lsStats.path("max_drawdown"), ls.maxDrawdown());
            mismatched(at + ".ls.sharpe", lsStats.path("sharpe"), ls.sharpe());
            assertThat(ls.topGroup()).isEqualTo(lsStats.path("top_group").asText());
            assertThat(ls.bottomGroup()).isEqualTo(lsStats.path("bottom_group").asText());
            assertThat(ls.portfolioType()).isEqualTo(lsStats.path("portfolio_type").asText());
            assertThat(ls.executableShort()).isEqualTo(lsStats.path("executable_short").asBoolean());
        } else {
            assertThat(ls).as("%s ls_stats 空", at).isNull();
        }
    }

    private static List<String> listOfStrings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(v -> out.add(v.asText()));
        return out;
    }

    private static Double optDouble(JsonNode node) {
        return node == null || node.isNull() ? null : node.asDouble();
    }

    /** 期望（舍入值/null）与实际（含 NaN→null 归一）的比对；不一致即断言失败。 */
    private static void mismatched(String key, JsonNode expected, Double actual) {
        Double e = expected == null || expected.isNull() ? null : expected.asDouble();
        Double a = actual == null || Double.isNaN(actual) ? null : actual;
        if ((e == null) != (a == null)) {
            throw new AssertionError(key + ": null/NaN 语义不等价 (expected=" + e + ", actual=" + a + ")");
        }
        if (e == null) {
            return;
        }
        String mismatch = Math.abs(e - a) <= ABS_FLOOR
                || Math.abs(e - a) / Math.max(Math.abs(e), Math.abs(a)) <= TOLERANCE
                ? null : "rel 容差超限";
        assertThat(mismatch).as("%s: expected=%s, actual=%s", key, e, a).isNull();
    }
}
