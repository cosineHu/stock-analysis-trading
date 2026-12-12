package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * open_t 建仓口径请求面（M154 对齐上游 2f27d5394）：matching/entry_fill 放行
 * open_t；exit_fill Literal 不变（当日开盘卖出无意义）；matching=open_t 的出场
 * 档归一 close_t。
 */
class BacktestOpenTRequestTest {

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy_id", "ma_golden_cross");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    @Test
    void openTMatchingAcceptedAndExitNormalized() {
        var params = BacktestRequests.fromBody(body("matching", "open_t"));
        assertThat(params.effectiveEntryFill()).isEqualTo("open_t");
        assertThat(params.effectiveExitFill()).isEqualTo("close_t");
    }

    @Test
    void openTEntryFillAcceptedAndExplicitExitUntouched() {
        var params = BacktestRequests.fromBody(
                body("entry_fill", "open_t", "exit_fill", "open_t+1"));
        assertThat(params.effectiveEntryFill()).isEqualTo("open_t");
        assertThat(params.effectiveExitFill()).isEqualTo("open_t+1");
    }

    @Test
    void legacyCloseTUnchanged() {
        var params = BacktestRequests.fromBody(body("matching", "close_t"));
        assertThat(params.effectiveEntryFill()).isEqualTo("close_t");
        assertThat(params.effectiveExitFill()).isEqualTo("close_t");
    }

    @Test
    void openTExitFillRejected() {
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("exit_fill", "open_t")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("exit_fill must be close_t, open_t+1 or signal_next_minute");
        // matching/entry_fill 的 signal_next_minute 依旧拒绝（口径面不放宽）
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("entry_fill", "signal_next_minute")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("must be close_t, open_t or open_t+1");
    }
}
