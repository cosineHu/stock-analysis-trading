package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 价格口径 / 快照面请求面契约（M147 + M150）。
 *
 * <p>M147：上游 {@code BacktestPriceBasis} 与 {@code snapshot} 两个请求键此前
 * 在本仓**完全不读**（传 hfq 拿前复权结果、传 snapshot 拿普通日线回测，零提示），
 * 先钉成显式拒绝。M150：hfq 真落地（面板 × total + 整手回交易所口径），故 hfq
 * 转为放行。M151：hfq × minute_fill 组合放行（分钟细化价按 scale 双向换算，
 * {@code BacktestEngine.refill}/​{@code minuteTriggerPrice}）；仍拒 dynamic
 * （需交易所报价回放）与 snapshot。
 */
class BacktestPriceBasisRejectionTest {

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy_id", "ma_golden_cross");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    @Test
    void hfqAcceptedDynamicRejectedLoud() {
        // M150：hfq 已落地（面板 × total），放行且入 job key
        var hfq = BacktestRequests.fromBody(body("price_basis", "hfq"));
        assertThat(hfq.priceBasis()).isEqualTo("hfq");
        assertThat(BacktestRequests.canonicalKeyPayload(hfq))
                .contains("price_basis=hfq");
        // dynamic 需交易所报价回放，仍显式拒绝
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("price_basis", "dynamic")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("dynamic")
                .hasMessageContaining("未支持");
    }

    @Test
    void unknownPriceBasisRejectedAsParamError() {
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("price_basis", "raw")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("price_basis must be qfq or hfq");
    }

    @Test
    void qfqAcceptedAndAbsentMeansQfqAndKeyUnchanged() {
        var explicit = BacktestRequests.fromBody(body("price_basis", "qfq"));
        var absent = BacktestRequests.fromBody(body());
        assertThat(explicit.priceBasis()).isEqualTo("qfq");
        assertThat(absent.priceBasis()).isEqualTo("qfq");
        // qfq 不并入 key（上游 if price_basis != "qfq" 同位）——存量 job key 逐字节不变
        assertThat(BacktestRequests.canonicalKeyPayload(explicit))
                .doesNotContain("price_basis=")
                .isEqualTo(BacktestRequests.canonicalKeyPayload(absent));
    }

    @Test
    void hfqWithMinuteFillAccepted() {
        // M151：hfq × minute_fill 放行（引擎按 scale 双向换算细化价）；入 key 同前
        var combo = BacktestRequests.fromBody(body("price_basis", "hfq", "minute_fill", "true"));
        assertThat(combo.priceBasis()).isEqualTo("hfq");
        assertThat(combo.minuteFill()).isTrue();
        assertThat(BacktestRequests.canonicalKeyPayload(combo))
                .contains("price_basis=hfq");
    }

    @Test
    void queryFaceAcceptsHfq() {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("strategy_id", "ma_golden_cross");
        query.put("price_basis", "hfq");
        assertThat(BacktestRequests.fromQuery(query).priceBasis()).isEqualTo("hfq");
    }

    @Test
    void snapshotReferenceRejected() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("id", "snap_20260101");
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("snapshot", snapshot)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("快照回测")
                .hasMessageContaining("显式拒绝");
    }

    @Test
    void filterDataVersionEntersJobKey() {
        var withVersion = BacktestRequests.fromBody(body("filter_data_version", "digest-abc"));
        var otherVersion = BacktestRequests.fromBody(body("filter_data_version", "digest-xyz"));
        var absent = BacktestRequests.fromBody(body());

        assertThat(BacktestRequests.canonicalKeyPayload(withVersion))
                .isNotEqualTo(BacktestRequests.canonicalKeyPayload(otherVersion));
        assertThat(BacktestRequests.canonicalKeyPayload(withVersion))
                .isNotEqualTo(BacktestRequests.canonicalKeyPayload(absent));
        assertThat(withVersion.filterDataVersion()).isEqualTo("digest-abc");
        assertThat(absent.filterDataVersion()).isNull();
    }

    @Test
    void filterDataVersionKeyParityBetweenBodiesAndCancelQueryString() {
        var fromBody = BacktestRequests.fromBody(body("filter_data_version", "digest-abc"));
        var fromQs = BacktestRequests.fromQs(
                "strategy_id=ma_golden_cross&filter_data_version=digest-abc");
        // cancel 侧重算 key 必须与 stream 侧逐字节一致（TSP 同款约束）
        assertThat(BacktestRequests.canonicalKeyPayload(fromQs))
                .isEqualTo(BacktestRequests.canonicalKeyPayload(fromBody));
    }
}
