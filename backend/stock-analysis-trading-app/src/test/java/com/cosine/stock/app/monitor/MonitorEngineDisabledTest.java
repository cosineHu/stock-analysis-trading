package com.cosine.stock.app.monitor;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 引擎门禁（票 M3-05）：管线总开关关闭（app.pipeline.enabled=false，离线演练
 * flags）时引擎禁用——两个驱动点直接跳过（零依赖触达：构造参数可为 null 的
 * 门禁语义验证），状态可查（enabled=false + skipped 计数）。
 */
class MonitorEngineDisabledTest {

    @Test
    void disabledEngineSkipsBothDrivePointsAndReportsState() {
        MonitorEngineExe engine = new MonitorEngineExe(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null,         // M148：+ ParquetInstrumentsRepository（门禁关闭零触达）
                null, null,   // M138：+ StrategyConfigExe（门禁关闭时零依赖触达）
                null,         // M140：+ ExtEvaluationContext（同上——门禁关闭零触达）
                Clock.systemUTC(),
                false,   // app.pipeline.enabled=false（离线演练 flags）
                20, 50);

        engine.onQuoteTick();
        engine.onPipelineSucceeded("post-market", LocalDate.of(2026, 7, 10));

        Map<String, Object> status = engine.status();
        assertThat(status.get("enabled")).isEqualTo(false);
        assertThat(((Number) status.get("skipped_tick_count")).longValue()).isEqualTo(2);
        assertThat(((Number) status.get("tick_count")).longValue()).isZero();
        assertThat(((Number) status.get("cooldown_entries")).longValue()).isZero();
    }
}
