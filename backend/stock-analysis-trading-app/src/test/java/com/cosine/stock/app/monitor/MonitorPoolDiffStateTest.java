package com.cosine.stock.app.monitor;

import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PoolDiffState 契约锁（M139 Site 1）：监控策略池基线与三向差分的唯一实现点。
 *
 * <p>语义（TSP _rule_state_signature 镜像 + M138 overlay 签名向量落点）：
 * <ol>
 *   <li>首轮 → 只记基线，EMPTY（firstRoundOrEdited）——绝不把「全部标的」当成
 *       全量入场事件轰炸；</li>
 *   <li>签名编辑（score_min / overlay 条件组等任一变化）→ 同首轮——防编辑后的
 *       陈旧批量误报/移出；</li>
 *   <li>稳定签名下 → 三向差分（新进 / 新出 / 移出池）；</li>
 *   <li>retainKeys 出清消失规则的基线（防无界增长 + 复建规则重新走首轮）。</li>
 * </ol>
 */
class MonitorPoolDiffStateTest {

    @Test
    void firstRoundRecordsBaselineOnly() {
        var state = new MonitorEngineExe.PoolDiffState();
        var diff = state.update("k", "sig1", Set.of("A", "B"), Set.of("A"));
        assertThat(diff.firstRoundOrEdited()).isTrue();
        assertThat(diff.hasEvents()).isFalse();
        assertThat(diff.entryFresh()).isEmpty();
    }

    @Test
    void signatureEditResetsBaseline() {
        var state = new MonitorEngineExe.PoolDiffState();
        state.update("k", "sig1", Set.of("A"), Set.of());
        // score_min / overlay 条件组等语义编辑 → 签名变 → 基线重置（不触发）
        var diff = state.update("k", "sig2", Set.of("A", "X"), Set.of());
        assertThat(diff.firstRoundOrEdited()).isTrue();
        assertThat(diff.hasEvents()).isFalse();
        // 下一轮（签名稳定）：以编辑轮集合为新基线做差分——不补发编辑前的差异
        // （防陈旧批量误报的语义本体：编辑当轮集合整体成为基线）
        var after = state.update("k", "sig2", Set.of("A", "X", "Y"), Set.of());
        assertThat(after.firstRoundOrEdited()).isFalse();
        assertThat(after.entryFresh()).containsExactly("Y");
        assertThat(after.poolExit()).isEmpty();
    }

    @Test
    void stableSignatureYieldsThreeWayDiff() {
        var state = new MonitorEngineExe.PoolDiffState();
        state.update("k", "sig", Set.of("A", "B"), Set.of());
        // 本期：B/D 新进出场通道，A 离开入场通道（移出池），C 新进出场通道
        var diff = state.update("k", "sig", Set.of("B", "D"), Set.of("C"));
        assertThat(diff.firstRoundOrEdited()).isFalse();
        assertThat(diff.entryFresh()).containsExactly("D");
        assertThat(diff.exitFresh()).containsExactly("C");
        assertThat(diff.poolExit()).containsExactly("A");
        assertThat(diff.hasEvents()).isTrue();
    }

    @Test
    void noChangeYieldsNoEvents() {
        var state = new MonitorEngineExe.PoolDiffState();
        state.update("k", "sig", Set.of("A"), Set.of("B"));
        var diff = state.update("k", "sig", Set.of("A"), Set.of("B"));
        assertThat(diff.hasEvents()).isFalse();
        assertThat(diff.entryFresh()).isEmpty();
        assertThat(diff.exitFresh()).isEmpty();
        assertThat(diff.poolExit()).isEmpty();
    }

    @Test
    void retainKeysClearsEvictedRules() {
        var state = new MonitorEngineExe.PoolDiffState();
        state.update("k1", "sig", Set.of("A"), Set.of());
        state.update("k2", "sig", Set.of("B"), Set.of());
        assertThat(state.size()).isEqualTo(2);
        state.retainKeys(Set.of("k1"));
        assertThat(state.size()).isEqualTo(1);
        // 被出清的规则复建 → 重新走首轮基线（不轰炸）
        var rebuilt = state.update("k2", "sig", Set.of("B"), Set.of());
        assertThat(rebuilt.firstRoundOrEdited()).isTrue();
    }
}
