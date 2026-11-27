package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 策略化仓位请求面（M152）：position_sizing=policy + position_policy 内置 id 组合
 * 放行且入 job key；缺搭配/未知 id/无 policy 档位 fail-closed 400（此前 M4 面一律
 * 拒绝，M152 以 builtin 注册表承接引擎与内置模板面）。
 */
class BacktestPositionPolicyRequestTest {

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy_id", "ma_golden_cross");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    @Test
    void policyModeWithBuiltinIdAcceptedAndKeysByPolicy() {
        var volTarget = BacktestRequests.fromBody(body(
                "position_sizing", "policy", "position_policy", "vol_target",
                "position_policy_params", "{\"window\":10}"));
        assertThat(volTarget.positionSizing()).isEqualTo("policy");
        assertThat(volTarget.positionPolicy()).isEqualTo("vol_target");
        assertThat(volTarget.positionPolicyParams()).isEqualTo("{\"window\":10}");

        // 不同政策 id / 参数 → 不同 job key（cancel 侧同形，字段位早已在摘要里）
        var drawdown = BacktestRequests.fromBody(body(
                "position_sizing", "policy", "position_policy", "drawdown"));
        assertThat(BacktestRequests.canonicalKeyPayload(volTarget))
                .isNotEqualTo(BacktestRequests.canonicalKeyPayload(drawdown));
        var otherWindow = BacktestRequests.fromBody(body(
                "position_sizing", "policy", "position_policy", "vol_target",
                "position_policy_params", "{\"window\":20}"));
        assertThat(BacktestRequests.canonicalKeyPayload(volTarget))
                .isNotEqualTo(BacktestRequests.canonicalKeyPayload(otherWindow));
    }

    @Test
    void policyModeWithoutPolicyIdRejected() {
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("position_sizing", "policy")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("position_sizing=policy")
                .hasMessageContaining("vol_target");
    }

    @Test
    void unknownPolicyIdRejectedWithSupportedList() {
        assertThatThrownBy(() -> BacktestRequests.fromBody(body(
                "position_sizing", "policy", "position_policy", "up_mine")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("position_policy 未知")
                .hasMessageContaining("drawdown");
    }

    @Test
    void policyIdWithoutPolicyModeRejected() {
        assertThatThrownBy(() -> BacktestRequests.fromBody(body(
                "position_sizing", "equal", "position_policy", "vol_target")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("搭配 position_sizing=policy");
    }

    @Test
    void blankPolicyIdTreatedAsAbsentAndLegacyModesUnchanged() {
        // 空串 id = 未携带（Qs 面容错），equal 档不受影响
        var blank = BacktestRequests.fromBody(body(
                "position_sizing", "equal", "position_policy", " "));
        assertThat(blank.positionPolicy()).isNull();
        assertThat(blank.positionSizing()).isEqualTo("equal");
    }
}
