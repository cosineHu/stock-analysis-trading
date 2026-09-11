package com.cosine.stock.app.heatmap;

import java.time.Clock;
import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 热力图聚合单测（票 M8-03）：聚合算术（多板块 change_pct 映射 + 快照缺失行剔除）、
 * 无 key degraded（零上游调用）、上游失败 degraded（不抛）、缓存命中（调用计数）、
 * 非法 tag exe 层宽容（校验在 controller 层）。FuyaoClient 桩 = 子类覆写三新方法
 * （EventCalendarQryExeTest 同款 null, null 构造）。
 */
class HeatmapQryExeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 计数桩：三新方法可编程返回；catalog/snapshot 调用次数可断言（缓存命中/批量优先）。 */
    private static final class StubFuyao extends FuyaoClient {
        final ObjectMapper mapper = new ObjectMapper();
        final AtomicInteger catalogCalls = new AtomicInteger();
        final AtomicInteger snapshotCalls = new AtomicInteger();
        final AtomicInteger constituentsCalls = new AtomicInteger();

        Optional<String> catalogResult = Optional.empty();
        RuntimeException catalogThrow = null;
        Optional<String> snapshotResult = Optional.empty();
        RuntimeException snapshotThrow = null;

        StubFuyao() {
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
        public Optional<JsonNode> thsIndexCatalog(String apiKey, String tag) {
            catalogCalls.incrementAndGet();
            if (catalogThrow != null) {
                throw catalogThrow;
            }
            return catalogResult.flatMap(this::tree);
        }

        @Override
        public Optional<JsonNode> thsIndexConstituents(String apiKey, String indexCode) {
            constituentsCalls.incrementAndGet();
            return Optional.empty();
        }

        @Override
        public Optional<JsonNode> thsIndexSnapshot(String apiKey, List<String> indexCodes) {
            snapshotCalls.incrementAndGet();
            if (snapshotThrow != null) {
                throw snapshotThrow;
            }
            return snapshotResult.flatMap(this::tree);
        }
    }

    /** 目录样例：三行业板块（item[] 仅 thscode/name）。 */
    private static final String CATALOG = """
            {"timestamp": 1757400000000, "item": [
              {"thscode": "881101.TI", "name": "白酒"},
              {"thscode": "881102.TI", "name": "银行"},
              {"thscode": "881103.TI", "name": "证券"}
            ]}""";

    /** 快照样例：仅两行有行情（881103.TI 缺失 → 剔除）；price_change_ratio_pct 百分比数值。 */
    private static final String SNAPSHOT = """
            {"timestamp": null, "item": [
              {"thscode": "881101.TI", "last_price": 100.0, "price_change_ratio_pct": 1.74},
              {"thscode": "881102.TI", "last_price": 50.0, "price_change_ratio_pct": -0.85}
            ]}""";

    private static HeatmapQryExe exe(StubFuyao fuyao, String key, long ttlSeconds) {
        return new HeatmapQryExe(fuyao,
                key == null ? FuyaoKeyResolver.fixed(null, null) : FuyaoKeyResolver.fixed(key, FuyaoKeyResolver.SOURCE_USER),
                ttlSeconds, Clock.systemUTC());
    }

    @Test
    void aggregatesChangePctAsTemperatureAndDropsSnapshotMissingRows() {
        StubFuyao fuyao = new StubFuyao();
        fuyao.catalogResult = Optional.of(CATALOG);
        fuyao.snapshotResult = Optional.of(SNAPSHOT);
        HeatmapQryExe.HeatmapView view = exe(fuyao, "k", 60)
                .sectors("industry");

        assertThat(view.degraded()).isFalse();
        assertThat(view.tag()).isEqualTo("industry");
        assertThat(view.sectors()).hasSize(2);   // 881103.TI 快照缺失行剔除

        HeatmapQryExe.SectorView liquor = view.sectors().get(0);
        assertThat(liquor.name()).isEqualTo("白酒");
        assertThat(liquor.code()).isEqualTo("881101.TI");
        assertThat(liquor.changePct()).isEqualTo(1.74);
        assertThat(liquor.temp()).isEqualTo(liquor.changePct());   // MVP 等权：温度=涨跌幅
        HeatmapQryExe.SectorView bank = view.sectors().get(1);
        assertThat(bank.name()).isEqualTo("银行");
        assertThat(bank.temp()).isEqualTo(-0.85);

        // 成员数/涨跌 Top 如实 null（契约允许）；note 说明成分下钻待后续
        assertThat(liquor.memberCount()).isNull();
        assertThat(liquor.topGainer()).isNull();
        assertThat(liquor.topLoser()).isNull();
        assertThat(view.note()).contains("成分下钻待后续");

        // 批量优先：1 次目录 + 1 次快照（3 代码 < 分片 50）；零成分下钻调用
        assertThat(fuyao.catalogCalls.get()).isEqualTo(1);
        assertThat(fuyao.snapshotCalls.get()).isEqualTo(1);
        assertThat(fuyao.constituentsCalls.get()).isEqualTo(0);
    }

    @Test
    void noKeyDegradedWithZeroUpstreamCalls() {
        StubFuyao fuyao = new StubFuyao();
        fuyao.catalogResult = Optional.of(CATALOG);   // 有 key 也不会被碰到
        HeatmapQryExe.HeatmapView view = exe(fuyao, null, 60)
                .sectors("concept");

        assertThat(view.degraded()).isTrue();
        assertThat(view.sectors()).isEmpty();
        assertThat(view.note()).contains("未配置");
        assertThat(view.generatedAt()).isNotBlank();
        assertThat(fuyao.catalogCalls.get()).as("无 key 不打上游").isZero();
    }

    @Test
    void upstreamFailureAndNotReadyDegradeWithoutThrowing() {
        StubFuyao throwing = new StubFuyao();
        throwing.catalogThrow = FuyaoException.callerError(1001, "参数错误", "req-1");
        HeatmapQryExe.HeatmapView failed = exe(throwing, "k", 60)
                .sectors("industry");
        assertThat(failed.degraded()).isTrue();
        assertThat(failed.sectors()).isEmpty();
        assertThat(failed.note()).contains("上游调用失败");

        StubFuyao notReady = new StubFuyao();
        notReady.catalogResult = Optional.empty();   // 3002 未就绪语义 → empty
        HeatmapQryExe.HeatmapView ready = exe(notReady, "k", 60)
                .sectors("industry");
        assertThat(ready.degraded()).isTrue();
        assertThat(ready.note()).contains("未就绪");

        // 快照全缺失（目录成功但无行情行）→ 亦降级空态
        StubFuyao noRows = new StubFuyao();
        noRows.catalogResult = Optional.of(CATALOG);
        noRows.snapshotResult = Optional.of("{\"timestamp\": null, \"item\": []}");
        HeatmapQryExe.HeatmapView empty = exe(noRows, "k", 60)
                .sectors("industry");
        assertThat(empty.degraded()).isTrue();
        assertThat(empty.sectors()).isEmpty();
        assertThat(empty.note()).contains("无可用行");
    }

    @Test
    void cacheHitsWithinTtlAndRebuildsAfterExpiry() {
        StubFuyao fuyao = new StubFuyao();
        fuyao.catalogResult = Optional.of(CATALOG);
        fuyao.snapshotResult = Optional.of(SNAPSHOT);
        HeatmapQryExe exe = exe(fuyao, "k", 60);

        HeatmapQryExe.HeatmapView first = exe.sectors("industry");
        HeatmapQryExe.HeatmapView second = exe.sectors("industry");
        assertThat(fuyao.catalogCalls.get()).as("TTL 内命中缓存只算一次").isEqualTo(1);
        assertThat(second.generatedAt()).isEqualTo(first.generatedAt());
        assertThat(second.sectors()).isSameAs(first.sectors());

        // tag 分行缓存：另一 tag 独立现算
        fuyao.catalogResult = Optional.of(
                "{\"item\": [{\"thscode\": \"885001.TI\", \"name\": \"人工智能\"}]}");
        fuyao.snapshotResult = Optional.of(
                "{\"item\": [{\"thscode\": \"885001.TI\", \"price_change_ratio_pct\": 3.2}]}");
        HeatmapQryExe.HeatmapView concept = exe.sectors("concept");
        assertThat(concept.sectors()).hasSize(1);
        assertThat(concept.sectors().get(0).temp()).isEqualTo(3.2);
        assertThat(fuyao.catalogCalls.get()).isEqualTo(2);

        // TTL=0 → 每次现算（industry 缓存行立即过期）
        StubFuyao expiring = new StubFuyao();
        expiring.catalogResult = Optional.of(CATALOG);
        expiring.snapshotResult = Optional.of(SNAPSHOT);
        HeatmapQryExe noCache = exe(expiring, "k", 0);
        noCache.sectors("industry");
        noCache.sectors("industry");
        assertThat(expiring.catalogCalls.get()).as("TTL=0 每次现算").isEqualTo(2);
    }

    @Test
    void invalidTagIsToleratedAtExeLayer() {
        StubFuyao fuyao = new StubFuyao();
        HeatmapQryExe.HeatmapView view = exe(fuyao, "k", 60)
                .sectors("bogus");
        assertThat(view.degraded()).isTrue();
        assertThat(view.sectors()).isEmpty();
        assertThat(view.note()).contains("未知 tag");
        assertThat(fuyao.catalogCalls.get()).isZero();

        // 归一化：大小写/空白宽容（controller 校验同源）
        assertThat(HeatmapQryExe.normalizeTag(" INDUSTRY ")).isEqualTo("industry");
        assertThat(HeatmapQryExe.normalizeTag(null)).isNull();
        assertThat(HeatmapQryExe.normalizeTag("nope")).isNull();
    }
}
