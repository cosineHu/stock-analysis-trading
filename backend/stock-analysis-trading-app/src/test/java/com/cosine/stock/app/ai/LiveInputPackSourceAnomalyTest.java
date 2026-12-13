package com.cosine.stock.app.ai;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.app.monitor.AnomalyReasonExe;
import com.cosine.stock.domain.market.AnomalyReason;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.monitor.AlertRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 日报异动解释注入（§10.10 日报侧最小实现）单测：risk 数据段触发行追加官方
 * 解读 + 标签 + 尾行来源标注；无原因行原样（零编造）、reasonsOf 失败不降级
 * 清单本身（防御 catch）、批量去重后单次查询。依赖面全部轻桩（AlertRepository/
 * UserRepository 子类桩 + AnomalyReasonExe reasonsOf 覆写——ReportSchedulerTest
 * 用户桩先例），其余数据面传 null（逐节 try/catch 保证互不传染）。
 */
class LiveInputPackSourceAnomalyTest {

    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 9, 9);

    /** 编程式 reasonsOf 桩：返回值可编程、可抛、调用入参可捕获（批量去重断言）。 */
    private static final class StubReasons extends AnomalyReasonExe {

        final AtomicReference<List<String>> asked = new AtomicReference<>();
        final AtomicInteger calls = new AtomicInteger();
        RuntimeException throwOnCall = null;
        Map<String, AnomalyReason> answer = Map.of();

        StubReasons() {
            super(null, (SystemDataSourceKeys) null, Clock.systemUTC(), 300);
        }

        @Override
        public Map<String, AnomalyReason> reasonsOf(List<String> symbols) {
            calls.incrementAndGet();
            asked.set(symbols);
            if (throwOnCall != null) {
                throw throwOnCall;
            }
            return answer;
        }
    }

    /** alerts.list 轻桩：固定返回行（insert 等写面不触——日报侧只读）。 */
    private static final class StubAlerts extends AlertRepository {

        private final List<AlertRow> rows;

        StubAlerts(List<AlertRow> rows) {
            super(null);
            this.rows = rows;
        }

        @Override
        public List<AlertRow> list(long userId, long cutoffTs, int limit,
                                   String source, String type) {
            return rows;
        }
    }

    private static AlertRepository.AlertRow alert(String payloadSymbol) {
        String payload = "{\"symbol\": \"" + payloadSymbol + "\", \"message\": \"x\"}";
        return new AlertRepository.AlertRow(1L, 1757400000000L, 1L, "r1", "strategy",
                "price", payload);
    }

    private static UserRepository usersWithAdmin() {
        UserEntity admin = new UserEntity("admin", "hash", "管理员", "ADMIN") {
            @Override
            public Long getId() {
                return 1L;
            }
        };
        return new UserRepository() {
            @Override
            public List<UserEntity> findByRoleAndStatusOrderByIdAsc(String role, String status) {
                return List.of(admin);
            }

            @Override
            public Optional<Long> lockSystemUserForRegistration() {
                return Optional.of(0L);
            }

            @Override
            public Optional<UserEntity> findByUsername(String username) {
                return Optional.empty();
            }

            @Override
            public long countByIdGreaterThan(Long id) {
                return 0; // 假仓储无真实用户（首用户 ADMIN 语义不受影响——本测试不触注册路径）
            }

            @Override
            public Optional<UserEntity> findById(Long id) {
                return Optional.empty();
            }

            @Override
            public <S extends UserEntity> S save(S entity) {
                return entity;
            }

            @Override
            public <S extends UserEntity> Iterable<S> saveAll(Iterable<S> entities) {
                return List.of();
            }

            @Override
            public boolean existsById(Long id) {
                return false;
            }

            @Override
            public Iterable<UserEntity> findAll() {
                return List.of(admin);
            }

            @Override
            public Iterable<UserEntity> findAllById(Iterable<Long> ids) {
                return List.of();
            }

            @Override
            public long count() {
                return 1;
            }

            @Override
            public void deleteById(Long id) {
            }

            @Override
            public void delete(UserEntity entity) {
            }

            @Override
            public void deleteAllById(Iterable<? extends Long> ids) {
            }

            @Override
            public void deleteAll(Iterable<? extends UserEntity> entities) {
            }

            @Override
            public void deleteAll() {
            }
        };
    }

    private static LiveInputPackSource source(AlertRepository alerts, AnomalyReasonExe reasons) {
        return new LiveInputPackSource(new RealtimeProperties(), null, null, null,
                null, alerts, null, usersWithAdmin(), reasons, Clock.systemUTC());
    }

    private static String riskSegment(LiveInputPackSource src) {
        Map<String, String> segments = src.segments("当日", TRADE_DATE, null);
        return segments.get(AnalysisOrchestrateExe.EXPERT_RISK);
    }

    @Test
    void riskLinesAppendOfficialReasonAndSourceFooter() {
        StubReasons reasons = new StubReasons();
        reasons.answer = Map.of("600519.SH", new AnomalyReason("600519.SH", "贵州茅台",
                "大幅上涨", "主力资金持续流入，白酒板块情绪升温", List.of("主力净流入")));
        LiveInputPackSource src = source(new StubAlerts(List.of(
                alert("600519.SH"),
                alert("000001.SZ"))), reasons);

        String risk = riskSegment(src);

        // 命中行追加官方解读 + 标签（原样）；未命中行原样（零编造）
        assertThat(risk).contains("异动原因：主力资金持续流入，白酒板块情绪升温（大幅上涨）");
        assertThat(risk).contains("规则 r1");
        // 尾行统一标注来源
        assertThat(risk).contains("（异动原因来源：同花顺异动分析，官方解读原样）");
        // 去重后单次批量查询
        assertThat(reasons.calls.get()).isEqualTo(1);
        assertThat(reasons.asked.get()).containsExactly("600519.SH", "000001.SZ");
    }

    @Test
    void noReasonsKeepsLinesUntouchedWithoutFooter() {
        StubReasons reasons = new StubReasons();
        reasons.answer = Map.of();   // 上游未披露/未就绪：空
        LiveInputPackSource src = source(new StubAlerts(List.of(
                alert("600519.SH"))), reasons);

        String risk = riskSegment(src);

        assertThat(risk).doesNotContain("异动原因");
        assertThat(risk).contains("规则 r1");   // 清单本身不降级
    }

    @Test
    void reasonFetchFailureDoesNotBreakRiskSection() {
        StubReasons reasons = new StubReasons();
        reasons.throwOnCall = new IllegalStateException("upstream down");
        LiveInputPackSource src = source(new StubAlerts(List.of(
                alert("600519.SH"))), reasons);

        String risk = riskSegment(src);

        assertThat(risk).contains("规则 r1");           // 清单照常输出
        assertThat(risk).doesNotContain("异动原因");     // 失败不追加不编造
    }

    @Test
    void blankOrDirtyPayloadSymbolsAreSkippedFromQuery() {
        StubReasons reasons = new StubReasons();
        reasons.answer = Map.of();
        LiveInputPackSource src = source(new StubAlerts(List.of(
                alert(""),                       // 脏 payload：symbol 空串
                alert("600519.SH"))), reasons);

        riskSegment(src);

        assertThat(reasons.asked.get()).containsExactly("600519.SH");   // 空标的不进查询
    }
}
