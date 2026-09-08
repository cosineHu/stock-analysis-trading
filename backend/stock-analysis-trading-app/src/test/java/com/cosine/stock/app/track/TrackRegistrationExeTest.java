package com.cosine.stock.app.track;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.TrackErrors;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.storage.track.TrackRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 注册 CRUD 用例（票 M4-09）：参数快照 fail-closed 校验（策略 id 存在性 /
 * params 对 schema / matcher 白名单 / 日期形态——非法一律 400，不补默认值冒充）、
 * 启停幂等同态、注销级联、路径定位跨用户不可见（TRACK-006）、per-user 上限。
 * 存储面为 TestDouble（持久化缝归 TrackRepositoryPersistenceTest）。
 */
class TrackRegistrationExeTest {

    static final class RepoDouble extends TrackRepository {

        final Map<Long, TrackRegistrationRow> store = new TreeMap<>();
        final List<String> snapshots = new ArrayList<>();
        long sequence;

        RepoDouble() {
            super(null);
        }

        synchronized long put(long userId, String strategyRef, String paramsJson) {
            long id = ++sequence;
            store.put(id, new TrackRegistrationRow(id, userId, strategyRef, paramsJson, "ACTIVE",
                    Instant.parse("2026-08-03T00:00:00Z"), Instant.parse("2026-08-03T00:00:00Z")));
            return id;
        }

        @Override
        public synchronized long insert(long userId, String strategyRef, String paramsJson) {
            snapshots.add(paramsJson);
            return put(userId, strategyRef, paramsJson);
        }

        @Override
        public synchronized List<TrackRegistrationRow> list(long userId) {
            return store.values().stream().filter(r -> r.userId() == userId).toList();
        }

        @Override
        public synchronized java.util.Optional<TrackRegistrationRow> find(long userId, long id) {
            TrackRegistrationRow row = store.get(id);
            return row == null || row.userId() != userId
                    ? java.util.Optional.empty() : java.util.Optional.of(row);
        }

        @Override
        public synchronized long count(long userId) {
            return store.values().stream().filter(r -> r.userId() == userId).count();
        }

        @Override
        public synchronized int updateStatus(long userId, long id, String status) {
            TrackRegistrationRow row = store.get(id);
            if (row == null || row.userId() != userId) {
                return 0;
            }
            store.put(id, new TrackRegistrationRow(id, userId, row.strategyRef(), row.paramsJson(),
                    status, row.createdAt(), Instant.parse("2026-08-04T00:00:00Z")));
            return 1;
        }

        @Override
        public synchronized int delete(long userId, long id) {
            TrackRegistrationRow row = store.get(id);
            if (row == null || row.userId() != userId) {
                return 0;
            }
            store.remove(id);
            return 1;
        }
    }

    RepoDouble repo;
    TrackRegistrationExe exe;

    @BeforeEach
    void setUp() {
        repo = new RepoDouble();
        exe = new TrackRegistrationExe(repo, StrategyRegistry.withBuiltinDefaults(), 3);
    }

    private static Map<String, Object> body(String key, Object value) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("strategy_ref", "ma_golden_cross");
        if (key != null) {
            body.put(key, value);
        }
        return body;
    }

    @Test
    void createValidatesSnapshotFailClosedAndRoundTrips() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("vol_ratio_min", 2.0);
        Map<String, Object> matcher = new LinkedHashMap<>();
        matcher.put("matching", "open_t+1");
        matcher.put("max_positions", 5);
        Map<String, Object> body = body(null, null);
        body.put("params", Map.of("ma_golden_cross", params));
        body.put("matcher", matcher);
        body.put("symbols", List.of("600519.SH", "000001.SZ"));
        body.put("start_date", "2026-06-01");

        Map<String, Object> vo = exe.create(42L, body);
        assertThat(vo.get("id")).isEqualTo(1L);
        assertThat(vo.get("status")).isEqualTo("ACTIVE");
        assertThat(vo.get("strategy_ref")).isEqualTo("ma_golden_cross");
        @SuppressWarnings("unchecked")
        Map<String, Object> snapshot = (Map<String, Object>) vo.get("params");
        assertThat(snapshot.get("entry_strategies")).isEqualTo(List.of("ma_golden_cross"));
        assertThat(snapshot.get("exit_strategies")).isEqualTo(List.of("ma_golden_cross"));
        assertThat(snapshot.get("start_date")).isEqualTo("2026-06-01");
        assertThat(snapshot.get("symbols")).isEqualTo(List.of("600519.SH", "000001.SZ"));
        // 快照落库整体校验后持久化（jsonb 文本可解析）
        assertThat(repo.snapshots).hasSize(1);
        assertThat(repo.snapshots.get(0)).contains("\"matching\":\"OPEN_T_PLUS_1\"");
    }

    @Test
    void createRejectsUnknownStrategyAndBadParamsFailClosed() {
        // strategy_ref 未知（26 builtin 之外）→ TRACK-001
        Map<String, Object> unknown = body(null, null);
        unknown.put("strategy_ref", "my_alpha_bot");
        assertThatThrownBy(() -> exe.create(42L, unknown))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.STRATEGY_UNKNOWN));
        assertThat(repo.snapshots).isEmpty();   // fail-closed：不落库

        // entry_strategies 未知 → TRACK-001
        assertThatThrownBy(() -> exe.create(42L, body("entry_strategies", List.of("nope"))))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.STRATEGY_UNKNOWN));

        // params 对 schema 非法（vol_ratio_min 越上界 5.0）→ TRACK-002
        assertThatThrownBy(() -> exe.create(42L, body("params",
                Map.of("ma_golden_cross", Map.of("vol_ratio_min", 9.9)))))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.PARAMS_INVALID));

        // matcher 未知字段 → TRACK-003（白名单 fail-closed）
        assertThatThrownBy(() -> exe.create(42L, body("matcher", Map.of("moonshots", 1))))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.MATCHER_INVALID));

        // start_date 非 ISO → TRACK-004
        assertThatThrownBy(() -> exe.create(42L, body("start_date", "2026/06/01")))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.SNAPSHOT_FIELD_INVALID));
    }

    @Test
    void pauseResumeAndDeleteTransitionWithUserPredicate() {
        long id = (long) exe.create(42L, body("start_date", "2026-06-01")).get("id");

        // 跨用户不可见：pause/get/delete 均 TRACK-006
        assertThatThrownBy(() -> exe.pause(43L, id))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.REGISTRATION_NOT_FOUND));
        assertThatThrownBy(() -> exe.delete(43L, id))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.REGISTRATION_NOT_FOUND));

        assertThat(exe.pause(42L, id).get("status")).isEqualTo("PAUSED");
        assertThat(exe.pause(42L, id).get("status")).isEqualTo("PAUSED");   // 同态幂等
        assertThat(exe.resume(42L, id).get("status")).isEqualTo("ACTIVE");
        assertThat(exe.get(42L, id).get("status")).isEqualTo("ACTIVE");

        exe.delete(42L, id);
        assertThat(repo.store).doesNotContainKey(id);   // 注销级联（存储缝断言级联删三表）
        assertThatThrownBy(() -> exe.get(42L, id))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.REGISTRATION_NOT_FOUND));
    }

    @Test
    void createEnforcesPerUserLimitWhileOtherUsersUnaffected() {
        exe.create(42L, body(null, null));
        exe.create(42L, body(null, null));
        exe.create(42L, body(null, null));
        assertThatThrownBy(() -> exe.create(42L, body(null, null)))
                .isInstanceOfSatisfying(BizException.class, e ->
                        assertThat(e.getErrCode()).isEqualTo(TrackErrors.REGISTRATION_LIMIT_EXCEEDED));
        assertThat(exe.create(43L, body(null, null))).containsKey("id");   // 他人不受影响
    }
}
