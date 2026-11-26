package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 价格口径 / 快照面显式拒绝 + filter_data_version 并入 job key（M147）。
 *
 * <p>上游 {@code BacktestPriceBasis = Literal["qfq","hfq","dynamic"]} 与
 * {@code snapshot: DailySnapshotRef} 两个请求键此前在本仓**完全不读**：调用方
 * 传 {@code price_basis=hfq} 拿到的是前复权结果、传 {@code snapshot} 拿到的是
 * 普通日线回测，均无任何提示。长区间复权口径差别是数量级级别，静默按 qfq 跑
 * 比拒绝更贵——本锁把「显式拒绝」钉住。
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
    void hfqAndDynamicRejectedLoud() {
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("price_basis", "hfq")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("hfq")
                .hasMessageContaining("仅支持 qfq");
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("price_basis", "dynamic")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("dynamic")
                .hasMessageContaining("仅支持 qfq");
    }

    @Test
    void unknownPriceBasisRejectedAsParamError() {
        assertThatThrownBy(() -> BacktestRequests.fromBody(body("price_basis", "raw")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("price_basis must be qfq");
    }

    @Test
    void qfqAcceptedAndAbsentMeansQfq() {
        assertThat(BacktestRequests.fromBody(body("price_basis", "qfq")).strategyId())
                .isEqualTo("ma_golden_cross");
        assertThat(BacktestRequests.fromBody(body()).strategyId())
                .isEqualTo("ma_golden_cross");
    }

    @Test
    void queryFaceSameRejection() {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("strategy_id", "ma_golden_cross");
        query.put("price_basis", "hfq");
        assertThatThrownBy(() -> BacktestRequests.fromQuery(query))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅支持 qfq");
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
