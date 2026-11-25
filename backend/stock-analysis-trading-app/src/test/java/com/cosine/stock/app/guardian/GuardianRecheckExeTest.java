package com.cosine.stock.app.guardian;

import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.backtest.BacktestRequests;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票04 复验编排锚（桩回测执行体）：skipped/error/标定/三态落档/取消协作/
 * 汇总计数全路径。回测段面注入固定 stats 序列——数值口径的判定锚在
 * GuardianCheckPolicyTest，本测试只锚编排语义。
 */
class GuardianRecheckExeTest {

    @TempDir
    Path dir;

    /** 可编程段回测桩：按调用序吐 stats 或抛错。 */
    static final class StubBacktest extends BacktestJobExe {
        record Call(LocalDate start, LocalDate end) {
        }

        final List<Map<String, Object>> script;
        final AtomicInteger cursor = new AtomicInteger();
        final List<Call> calls = new ArrayList<>();

        StubBacktest(List<Map<String, Object>> script) {
            super(null, null, null, null, null, null, null, null, null, null, null,
                    null, null);   // M142：+ extContext / extFilters
            this.script = script;
        }

        @Override
        public Map<String, Object> executeSync(BacktestRequests.StrategyParams params) {
            calls.add(new Call(params.start(), params.end()));
            int i = cursor.getAndIncrement();
            if (i >= script.size()) {
                throw new IllegalStateException("script exhausted");
            }
            Map<String, Object> next = script.get(i);
            if (next.containsKey("__throw__")) {
                throw new IllegalStateException(String.valueOf(next.get("__throw__")));
            }
            Map<String, Object> payload = new HashMap<>();
            payload.put("stats", next);
            payload.put("error", null);   // Map.of 不收 null 值——error 面必须显式 null
            return payload;
        }
    }

    private DataProperties props() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return props;
    }

    /** enriched 分区夹具：days 个交易日（跳过周末，使 chooseK/窗口可用）。 */
    private void seedEnriched(int days) throws Exception {
        Path enriched = dir.resolve("kline_daily_enriched");
        Files.createDirectories(enriched);
        LocalDate d = LocalDate.of(2026, 1, 5);
        int added = 0;
        while (added < days) {
            if (d.getDayOfWeek().getValue() <= 5) {
                Files.createDirectories(enriched.resolve("date=" + d));
                added++;
            }
            d = d.plusDays(1);
        }
    }

    private GuardianConfigExe config() {
        return new GuardianConfigExe(new SettingStub());
    }

    /** SettingResolveQryExe 桩：回默认值面（config 键值经 GuardianConfigRules 兜底）。 */
    static final class SettingStub extends SettingResolveQryExe {
        SettingStub() {
            super(null, null, null);
        }

        @Override
        public Resolved resolve(long userId, String configKey) {
            String value = switch (configKey) {
                case "guardian.schedule_enabled" -> "false";
                case "guardian.watch_pct" -> "0.2";
                case "guardian.retire_pct" -> "0.5";
                case "guardian.k_max" -> "4";
                case "guardian.lab_mined_slot_limit" -> "10";
                default -> throw new IllegalStateException(configKey);
            };
            return new Resolved(value, "registry_default");
        }
    }

    @Test
    void recheckCalibratesTrailingBaselineThenJudgesHealthy() throws Exception {
        seedEnriched(400);
        GuardianProfileStore store = new GuardianProfileStore(props());
        store.createBaseline("s_ok", "trailing_reference", "sharpe", LocalDate.of(2026, 6, 1).toString(),
                new LinkedHashMap<>(), Map.of());
        // 段脚本：首段=标定（score 1.0），复验 4 段各 score 0.95 → healthy
        List<Map<String, Object>> script = new ArrayList<>();
        script.add(stats(1.0, 300, -0.15));
        for (int i = 0; i < 4; i++) {
            script.add(stats(0.95, 40, -0.10));
        }
        StubBacktest backtest = new StubBacktest(script);
        GuardianRunRegistry registry = new GuardianRunRegistry(new StubRepo());
        GuardianRecheckExe exe = new GuardianRecheckExe(registry, store, config(),
                backtest, props());
        var run = registry.register(7L, "run-1", "manual", "sig", "{\"mode\":\"recheck\"}");
        registry.markRunning(run);
        exe.execute(run);
        assertThat(run.status()).isEqualTo("succeeded");
        // 标定回填：基线 metrics 带 score + calibrated_at
        Map<String, Object> profile = store.find("s_ok").orElseThrow();
        Map<?, ?> baseline = (Map<?, ?>) profile.get("baseline");
        Map<?, ?> metrics = (Map<?, ?>) baseline.get("metrics");
        assertThat(metrics.get("score")).isEqualTo(1.0);
        assertThat(metrics.get("calibrated_at")).isNotNull();
        // 状态 healthy；check 落档带 k/robust/degradation
        assertThat(profile.get("status")).isEqualTo("healthy");
        List<?> checks = (List<?>) profile.get("checks");
        assertThat(checks).hasSize(1);
        Map<?, ?> check = (Map<?, ?>) checks.get(0);
        assertThat(check.get("verdict")).isEqualTo("healthy");
        assertThat(check.get("k")).isEqualTo(4);
        assertThat(check.get("skipped")).isEqualTo(false);
        // 汇总计数：checked=1
        var summary = run.summary();
        assertThat(summary.get("checked").asInt()).isEqualTo(1);
        assertThat(summary.get("algorithm_version").asText()).isEqualTo("guardian-v1");
    }

    @Test
    void skipsWhenNewTradingDaysInsufficient() throws Exception {
        // 基线 data_as_of = 最新分区日 → 新交易日 0 → skipped
        seedEnriched(60);
        GuardianProfileStore store = new GuardianProfileStore(props());
        store.createBaseline("s_skip", "mining_gate", "sharpe", "2026-12-31",
                Map.of("score", 1.0), Map.of());
        StubBacktest backtest = new StubBacktest(List.of());
        GuardianRunRegistry registry = new GuardianRunRegistry(new StubRepo());
        GuardianRecheckExe exe = new GuardianRecheckExe(registry, store, config(),
                backtest, props());
        var run = registry.register(7L, "run-2", "manual", "sig", "{}");
        registry.markRunning(run);
        exe.execute(run);
        assertThat(run.status()).isEqualTo("succeeded");
        var summary = run.summary();
        assertThat(summary.get("skipped").asInt()).isEqualTo(1);
        assertThat(summary.get("checked").asInt()).isZero();
        assertThat(backtest.calls).isEmpty();   // skipped 不触发任何回测
        List<?> checks = (List<?>) store.find("s_skip").orElseThrow().get("checks");
        Map<?, ?> check = (Map<?, ?>) checks.get(0);
        assertThat(check.get("skipped")).isEqualTo(true);
        assertThat(String.valueOf(check.get("reason"))).contains("新交易日不足");
    }

    @Test
    void missingSegmentsCapVerdictAtWatch() throws Exception {
        seedEnriched(400);
        GuardianProfileStore store = new GuardianProfileStore(props());
        store.createBaseline("s_cap", "mining_gate", "sharpe", LocalDate.of(2026, 6, 1).toString(),
                Map.of("score", 1.0, "n_trades", 200), Map.of());
        // 段脚本：4 段中第 3 段抛错 → missing=1 → 即使退化 0.6 也封顶 watch
        List<Map<String, Object>> script = new ArrayList<>();
        script.add(stats(0.4, 50, -0.12));
        script.add(stats(0.4, 50, -0.12));
        script.add(Map.of("__throw__", "engine boom"));
        script.add(stats(0.4, 50, -0.12));
        StubBacktest backtest = new StubBacktest(script);
        GuardianRunRegistry registry = new GuardianRunRegistry(new StubRepo());
        GuardianRecheckExe exe = new GuardianRecheckExe(registry, store, config(),
                backtest, props());
        var run = registry.register(7L, "run-3", "manual", "sig", "{}");
        registry.markRunning(run);
        exe.execute(run);
        Map<?, ?> profile = store.find("s_cap").orElseThrow();
        assertThat(profile.get("status")).isEqualTo("watch");
        List<?> checks = (List<?>) profile.get("checks");
        Map<?, ?> check = (Map<?, ?>) checks.get(0);
        assertThat(check.get("incomplete")).isEqualTo(true);
        // 3 个有限段 → robust 分数仍在（有限值），verdict reasons 含段失败文案
        Map<?, ?> robust = (Map<?, ?>) check.get("robust");
        assertThat(robust.get("score")).isNotNull();
        List<?> reasons = (List<?>) check.get("reasons");
        assertThat(reasons.stream().anyMatch(r -> String.valueOf(r).contains("个验证段回测失败")))
                .isTrue();
        // 段缺失封顶：即便退化 0.6 > 0.5 也不退役
        assertThat(reasons.stream().anyMatch(r -> String.valueOf(r).contains("较基线退化")))
                .isTrue();
    }

    @Test
    void cancelAtStrategyBoundaryLandsCancelled() throws Exception {
        seedEnriched(400);
        GuardianProfileStore store = new GuardianProfileStore(props());
        store.createBaseline("s_a", "mining_gate", "sharpe", LocalDate.of(2026, 6, 1).toString(),
                Map.of("score", 1.0), Map.of());
        store.createBaseline("s_b", "mining_gate", "sharpe", LocalDate.of(2026, 6, 1).toString(),
                Map.of("score", 1.0), Map.of());
        List<Map<String, Object>> script = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            script.add(stats(0.98, 40, -0.10));
        }
        StubBacktest backtest = new StubBacktest(script);
        GuardianRunRegistry registry = new GuardianRunRegistry(new StubRepo());
        // 取消钩子：第一个策略查完后置取消标志（模拟用户 cancel 竞态面）
        GuardianRecheckExe exe = new GuardianRecheckExe(registry, store, config(),
                backtest, props()) {
            @Override
            public void execute(GuardianRunRegistry.GuardianRun run) {
                // 首策略边界后取消：注册 cancel 事件面（真实路径 = registry.cancel）
                registry.cancel(run.userId(), run.runId());
                super.execute(run);
            }
        };
        var run = registry.register(7L, "run-4", "manual", "sig", "{}");
        registry.markRunning(run);
        exe.execute(run);
        assertThat(run.status()).isEqualTo("cancelled");
        var summary = run.summary();
        assertThat(summary.get("status").asText()).isEqualTo("cancelled");
    }

    @Test
    void strategyWithoutProfileSurvivesAsErrorCheck() throws Exception {
        seedEnriched(400);
        GuardianProfileStore store = new GuardianProfileStore(props());
        // 档案 baseline data_as_of 缺失（损坏面）→ error check 落档
        store.createBaseline("s_bad", "trailing_reference", "sharpe", "not-a-date",
                Map.of(), Map.of());
        StubBacktest backtest = new StubBacktest(List.of());
        GuardianRunRegistry registry = new GuardianRunRegistry(new StubRepo());
        GuardianRecheckExe exe = new GuardianRecheckExe(registry, store, config(),
                backtest, props());
        var run = registry.register(7L, "run-5", "manual", "sig", "{}");
        registry.markRunning(run);
        exe.execute(run);
        assertThat(run.status()).isEqualTo("succeeded");   // 单策略失败不中断整体
        var summary = run.summary();
        assertThat(summary.get("errors").asInt()).isEqualTo(1);
        List<?> checks = (List<?>) store.find("s_bad").orElseThrow().get("checks");
        Map<?, ?> check = (Map<?, ?>) checks.get(0);
        assertThat(String.valueOf(check.get("error"))).contains("ISO");
    }

    private static Map<String, Object> stats(double sharpe, int nTrades, double maxDrawdown) {
        Map<String, Object> m = new HashMap<>();
        m.put("sharpe", sharpe);
        m.put("n_trades", nTrades);
        m.put("max_drawdown", maxDrawdown);
        return m;
    }

    /** 仓储桩（同 GuardianRunOrchestrationTest 的最小镜像）。 */
    static final class StubRepo extends GuardianRunIndexRepository {
        StubRepo() {
            super(null);
        }

        @Override
        public void insert(String runId, long userId, String source, String signature,
                           String requestJson) {
        }

        @Override
        public int updateStatus(long userId, String runId, String newStatus) {
            return 1;
        }

        @Override
        public int updateSummary(long userId, String runId, String summaryJson) {
            return 1;
        }

        @Override
        public int updateError(long userId, String runId, String error) {
            return 1;
        }
    }
}
