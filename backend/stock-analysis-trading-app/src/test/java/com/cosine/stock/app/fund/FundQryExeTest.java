package com.cosine.stock.app.fund;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.fund.FundQryExe.FundView;
import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.client.exception.FundErrors;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoFundClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 基金查询执行器单测（§10.11 MVP）：投影面（record + @JsonProperty snake 的
 * accessor 断言）、code/type 解析规则（后缀/首位推导 fail-closed FUND-001）、
 * days→range 就近映射与 1..1826 护栏、无 key degraded 零上游调用、上游失败
 * degraded 不抛（3004 语义如实进 note）、TTL 缓存命中计数（降级结果同样占
 * TTL——负缓存防重试风暴）。FuyaoFundClient 桩 = 子类覆写三方法
 * （HeatmapQryExeTest StubFuyao 同款）。
 */
class FundQryExeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 计数桩：三方法可编程返回/抛出；入参可捕获（range/thscode 断言）。 */
    private static final class StubFund extends FuyaoFundClient {

        final ObjectMapper mapper = new ObjectMapper();
        final AtomicInteger profileCalls = new AtomicInteger();
        final AtomicInteger navCalls = new AtomicInteger();
        final AtomicInteger snapshotCalls = new AtomicInteger();
        final AtomicReference<String> navRange = new AtomicReference<>();
        final AtomicReference<String> navThscode = new AtomicReference<>();

        Optional<String> profileResult = Optional.empty();
        RuntimeException profileThrow = null;
        Optional<String> navResult = Optional.empty();
        RuntimeException navThrow = null;
        Optional<String> snapshotResult = Optional.empty();
        RuntimeException snapshotThrow = null;

        StubFund() {
            super(null, null);
        }

        Optional<JsonNode> tree(String json) {
            try {
                return Optional.of(mapper.readTree(json));
            } catch (Exception e) {
                return Optional.empty();
            }
        }

        @Override
        public Optional<JsonNode> profileDetail(String apiKey, FundType fundType, String thscode) {
            profileCalls.incrementAndGet();
            if (profileThrow != null) {
                throw profileThrow;
            }
            return profileResult.flatMap(this::tree);
        }

        @Override
        public Optional<JsonNode> nav(String apiKey, FundType fundType, String thscode,
                                      String range, String navType) {
            navCalls.incrementAndGet();
            navRange.set(range);
            navThscode.set(thscode);
            if (navThrow != null) {
                throw navThrow;
            }
            return navResult.flatMap(this::tree);
        }

        @Override
        public Optional<JsonNode> marketSnapshot(String apiKey, String thscode) {
            snapshotCalls.incrementAndGet();
            if (snapshotThrow != null) {
                throw snapshotThrow;
            }
            return snapshotResult.flatMap(this::tree);
        }
    }

    private static final String PROFILE = """
            {"timestamp": 1757409600000, "item": [{
              "thscode": "159915.SZ", "ticker": "159915",
              "fund_name": "易方达创业板ETF", "estab_date": 1311801600000,
              "mgmt_name": "易方达基金管理有限公司", "manager_name": "刘树荣",
              "fund_scale": 42.83, "unit_nav": 2.103,
              "manager_info": [{"manager_name": "刘树荣", "tenure_return_pct": 38.52,
                                "tenure_days": 2400}]
            }]}""";

    private static final String NAV = """
            {"timestamp": 1757409600000, "item": [
              {"nav_date": 1786377600000, "unit_nav": 2.088, "adj_nav": 2.088},
              {"nav_date": 1789056000000, "unit_nav": 2.103, "adj_nav": null}
            ]}""";

    private static final String SNAPSHOT = """
            {"timestamp": 1757409600000, "item": [{
              "thscode": "159915.SZ", "ticker": "159915",
              "last_price": 2.115, "prev_price": 2.103,
              "price_change_ratio_pct": 0.57, "volume": 183452900
            }]}""";

    private static FundQryExe exe(StubFund fund, String key) {
        return new FundQryExe(fund,
                key == null ? FuyaoKeyResolver.fixed(null, null)
                        : FuyaoKeyResolver.fixed(key, FuyaoKeyResolver.SOURCE_USER),
                900, 300, 60, 3600, Clock.systemUTC());
    }

    // ---------------- 解析规则 ----------------

    @Test
    void resolveDerivesSuffixAndType() {
        assertThat(FundQryExe.resolve("159915", null))
                .isEqualTo(new FundQryExe.FundRef("159915.SZ", "exchange"));
        assertThat(FundQryExe.resolve("510300", null))
                .isEqualTo(new FundQryExe.FundRef("510300.SH", "exchange"));
        assertThat(FundQryExe.resolve("025480.OF", null))
                .isEqualTo(new FundQryExe.FundRef("025480.OF", "otc"));
        // 显式 type 胜过默认推导（场外裸代码 → .OF）
        assertThat(FundQryExe.resolve("025480", "otc"))
                .isEqualTo(new FundQryExe.FundRef("025480.OF", "otc"));
        assertThat(FundQryExe.resolve("180101", "reits"))
                .isEqualTo(new FundQryExe.FundRef("180101.SZ", "reits"));
    }

    @Test
    void resolveFailsClosedOnBadInput() {
        assertThatThrownBy(() -> FundQryExe.resolve(null, null))
                .isInstanceOfSatisfying(BizException.class,
                e -> assertThat(e.getErrCode()).isEqualTo(FundErrors.PARAM_INVALID));
        assertThatThrownBy(() -> FundQryExe.resolve("abc123", null))
                .isInstanceOfSatisfying(BizException.class,
                e -> assertThat(e.getErrCode()).isEqualTo(FundErrors.PARAM_INVALID));
        assertThatThrownBy(() -> FundQryExe.resolve("025480", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("type=otc");   // 裸 0 开头无法推导市场
        assertThatThrownBy(() -> FundQryExe.resolve("159915", "bogus"))
                .isInstanceOfSatisfying(BizException.class,
                e -> assertThat(e.getErrCode()).isEqualTo(FundErrors.PARAM_INVALID));
    }

    @Test
    void rangeOfDaysMapsNearestEnumWithGuardrail() {
        assertThat(FundQryExe.rangeOfDays(7)).isEqualTo("week");
        assertThat(FundQryExe.rangeOfDays(31)).isEqualTo("month");
        assertThat(FundQryExe.rangeOfDays(92)).isEqualTo("tmonth");
        assertThat(FundQryExe.rangeOfDays(186)).isEqualTo("hyear");
        assertThat(FundQryExe.rangeOfDays(366)).isEqualTo("year");
        assertThat(FundQryExe.rangeOfDays(730)).isEqualTo("twoyear");
        assertThat(FundQryExe.rangeOfDays(1095)).isEqualTo("tyear");
        assertThat(FundQryExe.rangeOfDays(1826)).isEqualTo("fyear");
        // 上限护栏 fail-closed（1..1826）
        assertThatThrownBy(() -> FundQryExe.rangeOfDays(0))
                .isInstanceOfSatisfying(BizException.class,
                e -> assertThat(e.getErrCode()).isEqualTo(FundErrors.PARAM_INVALID));
        assertThatThrownBy(() -> FundQryExe.rangeOfDays(1827))
                .isInstanceOfSatisfying(BizException.class,
                e -> assertThat(e.getErrCode()).isEqualTo(FundErrors.PARAM_INVALID));
    }

    // ---------------- 投影 + 缓存 ----------------

    @Test
    void profileProjectionAndTtlCacheHit() {
        StubFund fund = new StubFund();
        fund.profileResult = Optional.of(PROFILE);
        FundQryExe exe = exe(fund, "k");

        FundView<FundQryExe.ProfileView> view = exe.profile("159915", null);
        assertThat(view.degraded()).isFalse();
        assertThat(view.thscode()).isEqualTo("159915.SZ");
        assertThat(view.fundType()).isEqualTo("exchange");
        assertThat(view.body().fundName()).isEqualTo("易方达创业板ETF");
        assertThat(view.body().mgmtName()).contains("易方达");
        assertThat(view.body().managerName()).isEqualTo("刘树荣");
        assertThat(view.body().fundScale()).isEqualTo(42.83);
        assertThat(view.body().unitNav()).isEqualTo(2.103);
        assertThat(view.body().managers()).hasSize(1);
        assertThat(view.body().managers().get(0).managerName()).isEqualTo("刘树荣");
        assertThat(view.body().managers().get(0).tenureReturnPct()).isEqualTo(38.52);

        // TTL 内第二查：缓存命中，上游只打一次
        FundView<FundQryExe.ProfileView> second = exe.profile("159915", null);
        assertThat(fund.profileCalls.get()).isEqualTo(1);
        assertThat(second.body()).isSameAs(view.body());
    }

    @Test
    void navProjectsPointsAndPassesMappedRange() {
        StubFund fund = new StubFund();
        fund.navResult = Optional.of(NAV);
        FundQryExe exe = exe(fund, "k");

        FundView<FundQryExe.NavView> view = exe.nav("159915", 30, null);
        assertThat(view.degraded()).isFalse();
        assertThat(fund.navRange.get()).isEqualTo("month");   // days→range 就近映射
        assertThat(fund.navThscode.get()).isEqualTo("159915.SZ");
        assertThat(view.body().range()).isEqualTo("month");
        assertThat(view.body().points()).hasSize(2);
        // nav_date 毫秒戳 → CN 日历日归一（2026-09-09 真实留证同形态）
        assertThat(view.body().points().get(0).navDate()).isEqualTo("2026-08-11");
        assertThat(view.body().points().get(0).unitNav()).isEqualTo(2.088);
        // adj 列缺失如实 null（不补零）
        assertThat(view.body().points().get(1).adjNav()).isNull();
        assertThat(fund.navCalls.get()).isEqualTo(1);
    }

    @Test
    void snapshotProjectionAndUpstreamFailureDegrade() {
        StubFund fund = new StubFund();
        fund.snapshotResult = Optional.of(SNAPSHOT);
        FundQryExe exe = exe(fund, "k");

        FundView<FundQryExe.SnapshotRow> ok = exe.snapshot("159915", null);
        assertThat(ok.degraded()).isFalse();
        assertThat(ok.body().lastPrice()).isEqualTo(2.115);
        assertThat(ok.body().priceChangeRatioPct()).isEqualTo(0.57);
        assertThat(ok.body().volume()).isEqualTo(183452900L);

        // 上游 3004（场外基金无场内行情）→ degraded + note 如实，不抛 5xx
        StubFund otc = new StubFund();
        otc.snapshotThrow = FuyaoException.callerError(3004,
                "target fund type does not support this capability", "req-3004");
        FundQryExe otcExe = exe(otc, "k");
        FundView<FundQryExe.SnapshotRow> degraded = otcExe.snapshot("025480.OF", null);
        assertThat(degraded.degraded()).isTrue();
        assertThat(degraded.body()).isNull();
        assertThat(degraded.note()).contains("3004").contains("不支持");
        assertThat(otc.snapshotCalls.get()).isEqualTo(1);

        // 降级结果同样占 TTL（负缓存）：第二查不再打上游
        otcExe.snapshot("025480.OF", null);
        assertThat(otc.snapshotCalls.get()).isEqualTo(1);
    }

    @Test
    void noKeyDegradedWithZeroUpstreamCalls() {
        StubFund fund = new StubFund();
        fund.profileResult = Optional.of(PROFILE);   // 有 key 也不会被碰到
        FundQryExe exe = exe(fund, null);

        FundView<FundQryExe.ProfileView> view = exe.profile("159915", null);
        assertThat(view.degraded()).isTrue();
        assertThat(view.body()).isNull();
        assertThat(view.note()).contains("未配置");
        assertThat(fund.profileCalls.get()).as("无 key 不打上游").isZero();
    }

    @Test
    void notReady3002DegradesWithoutThrowing() {
        StubFund fund = new StubFund();
        fund.navResult = Optional.empty();   // 3002 未就绪语义 → empty
        FundView<FundQryExe.NavView> view = exe(fund, "k").nav("159915", 365, null);
        assertThat(view.degraded()).isTrue();
        assertThat(view.note()).contains("未就绪");
        assertThat(view.body()).isNull();
    }

    @Test
    void navDateNormalizesMsToCnCalendarDayAndPassesTextThrough() throws Exception {
        // 毫秒戳形态（真实上游实测）：1786377600000 → CN 2026-08-11（UTC 2026-08-10）
        assertThat(FundQryExe.navDateText(JSON.readTree(
                "{\"nav_date\": 1786377600000}"))).isEqualTo("2026-08-11");
        // 文本形态防御性透传 / 缺失如实 null
        assertThat(FundQryExe.navDateText(JSON.readTree(
                "{\"nav_date\": \"2026-08-11\"}"))).isEqualTo("2026-08-11");
        assertThat(FundQryExe.navDateText(JSON.readTree("{}"))).isNull();
        assertThat(FundQryExe.navDateText(JSON.readTree("{\"nav_date\": null}"))).isNull();
    }
}
