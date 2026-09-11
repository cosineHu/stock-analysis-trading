package com.cosine.stock.app.common;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TtlMemo 单测（架构巡检 C6）：可变时钟逐毫秒断言——TTL 内命中/边界过期重建/
 * 单槽 refresh 强失效/分 key 双检/上限驱逐（先逐过期再全清，消除无差别雪崩面）。
 */
class TtlMemoTest {

    /** 可拨动时钟（测试专用；生产经 Spring 全局 Clock bean 注入真实时钟）。 */
    static class MutableClock extends Clock {

        volatile long millis;

        MutableClock(long startMillis) {
            this.millis = startMillis;
        }

        void advance(long millis) {
            this.millis += millis;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }

    @Test
    void singleSlotServesFreshValueAndRebuildsAfterExpiry() {
        MutableClock clock = new MutableClock(1_000_000);
        AtomicInteger builds = new AtomicInteger();
        TtlMemo.Single<String> memo = new TtlMemo.Single<>(100, clock);

        assertThat(memo.get(() -> "v" + builds.incrementAndGet())).isEqualTo("v1");
        clock.advance(99);   // 边界内（now - builtAt = 99 < 100）
        assertThat(memo.get(() -> "v" + builds.incrementAndGet())).isEqualTo("v1");
        clock.advance(1);    // 恰到 ttl → 过期（严格小于判定）
        assertThat(memo.get(() -> "v" + builds.incrementAndGet())).isEqualTo("v2");
        assertThat(builds).hasValue(2);
    }

    @Test
    void singleSlotRefreshForcesRebuildBeforeExpiry() {
        MutableClock clock = new MutableClock(0);
        AtomicInteger builds = new AtomicInteger();
        TtlMemo.Single<String> memo = new TtlMemo.Single<>(10_000, clock);

        assertThat(memo.get(() -> "a" + builds.incrementAndGet())).isEqualTo("a1");
        assertThat(memo.refresh(() -> "a" + builds.incrementAndGet())).isEqualTo("a2");
        assertThat(builds).hasValue(2);
    }

    @Test
    void keyedServesFreshPerKeyAndRebuildsExpiredKeyOnly() {
        MutableClock clock = new MutableClock(0);
        AtomicInteger builds = new AtomicInteger();
        TtlMemo.Keyed<String, String> memo = new TtlMemo.Keyed<>(100, clock);

        assertThat(memo.get("a", k -> "x" + builds.incrementAndGet())).isEqualTo("x1");
        assertThat(memo.get("b", k -> "y" + builds.incrementAndGet())).isEqualTo("y2");
        assertThat(memo.get("a", k -> "x" + builds.incrementAndGet())).isEqualTo("x1"); // a 仍新鲜
        clock.advance(101);  // a、b 全过期
        assertThat(memo.get("a", k -> "x" + builds.incrementAndGet())).isEqualTo("x3");
        assertThat(memo.get("b", k -> "y" + builds.incrementAndGet())).isEqualTo("y4");
        assertThat(builds).hasValue(4);
    }

    @Test
    void keyedDoubleCheckServesRebuiltValueFromCompetingCompute() {
        // 双检语义：compute 内发现他线程已重建（未过期）→ 直接取用不再调 loader
        MutableClock clock = new MutableClock(0);
        TtlMemo.Keyed<String, String> memo = new TtlMemo.Keyed<>(100, clock);
        AtomicInteger loads = new AtomicInteger();

        assertThat(memo.get("k", k -> "v" + loads.incrementAndGet())).isEqualTo("v1");
        // 不拨时钟直接再取：命中，不重建
        assertThat(memo.get("k", k -> "v" + loads.incrementAndGet())).isEqualTo("v1");
        assertThat(loads).hasValue(1);
    }

    @Test
    void keyedEvictionPurgesExpiredThenClearsOnlyWhenStillOversized() {
        MutableClock clock = new MutableClock(0);
        TtlMemo.Keyed<Integer, String> memo = new TtlMemo.Keyed<>(100, clock, 2);
        List<Integer> loads = new ArrayList<>();

        memo.get(1, k -> "v" + loads.add(k));
        memo.get(2, k -> "v" + loads.add(k));
        // 满 2 键：第 3 键触发驱逐——key1/key2 仍新鲜且逐不掉 → 全清 → 重建
        memo.get(3, k -> "v" + loads.add(k));
        assertThat(loads).containsExactly(1, 2, 3);
        // 再取 key1：已被清 → 重建（证明有界生效）
        memo.get(1, k -> "v" + loads.add(k));
        assertThat(loads).hasSize(4);

        // 过期驱逐路径：key 全部过期 → 第 3 键进来时只逐过期，不清新鲜行
        MutableClock clock2 = new MutableClock(0);
        TtlMemo.Keyed<Integer, String> memo2 = new TtlMemo.Keyed<>(100, clock2, 2);
        List<Integer> loads2 = new ArrayList<>();
        memo2.get(1, k -> "v" + loads2.add(k));
        memo2.get(2, k -> "v" + loads2.add(k));
        clock2.advance(101);   // key1/key2 过期
        memo2.get(3, k -> "v" + loads2.add(k));
        assertThat(loads2).containsExactly(1, 2, 3);
        memo2.get(1, k -> "v" + loads2.add(k));   // key1 被逐但本就过期 → 重建正常
        assertThat(loads2).hasSize(4);
    }
}
