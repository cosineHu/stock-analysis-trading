package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 盘中板块切换走势（SECTOR-501 直移断言）：no_data 诚实状态族、分钟桶聚合
 * 等权口径、basis 前收盘基准、脏点剔除（±30% 不钳制）、综合分（涨幅归一 +
 * 资金流扩展列）、排除名单与成员数上限、cross 翻转计数、matrix 展示面。
 */
class SectorRotationExeTest {

    @TempDir
    Path tempDir;

    private static final LocalDate DAY = LocalDate.of(2026, 1, 8);
    private static final LocalDate PREV = LocalDate.of(2026, 1, 7);

    private ExtDataStore store() {
        return new ExtDataStore(tempDir.toAbsolutePath().toString());
    }

    private ParquetMinuteKlineRepository minuteRepo() {
        return new ParquetMinuteKlineRepository(tempDir.toAbsolutePath().toString());
    }

    private ParquetKlineRepository dailyRepo() {
        return new ParquetKlineRepository(tempDir.toAbsolutePath().toString());
    }

    private SectorRotationExe exe() {
        return new SectorRotationExe(minuteRepo(), dailyRepo(),
                new DimensionMapExe(store()), store());
    }

    private static MinuteKlineRow bar(String symbol, LocalDateTime t, double close) {
        return new MinuteKlineRow(symbol, t, close, close, close, close, 1.0, 100.0);
    }

    private void seedDimension() {
        ExtDataStore s = store();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("id", "dim1");
        config.put("mode", "snapshot");
        config.put("fields", List.of(
                Map.of("name", "symbol", "label", "代码"),
                Map.of("name", "concept_tag", "label", "概念")));
        s.writeConfig("dim1", config);
        s.writeSnapshotRows("dim1", List.of("symbol", "concept_tag"), List.of(
                Map.of("symbol", "600519.SH", "concept_tag", "AI算力"),
                Map.of("symbol", "000858.SZ", "concept_tag", "白酒"),
                Map.of("symbol", "300750.SZ", "concept_tag", "融资融券")));
    }

    private void seedMinuteAndDaily() {
        // 前收盘：600519=10.0、000858=20.0、300750=30.0
        dailyRepo().upsert(List.of(
                new KlineRow("600519.SH", PREV, 10, 10, 10, 10, 1.0, 1.0),
                new KlineRow("000858.SZ", PREV, 20, 20, 20, 20, 1.0, 1.0),
                new KlineRow("300750.SZ", PREV, 30, 30, 30, 30, 1.0, 1.0)));
        // 当日 3 根 5 分钟桶（09:35/09:40/09:45）：
        //   600519: 10.5/10.6/10.7 → pct +5%/+6%/+7%（AI算力）
        //   000858: 20.2/20.4/20.6 → +1%/+2%/+3%（白酒）
        //   300750: 45.0/45.0/45.0 → +50% 全脏点剔除（±30% 边界）
        List<MinuteKlineRow> bars = new java.util.ArrayList<>();
        LocalDateTime t1 = DAY.atTime(9, 35);
        LocalDateTime t2 = DAY.atTime(9, 40);
        LocalDateTime t3 = DAY.atTime(9, 45);
        bars.add(bar("600519.SH", t1, 10.5));
        bars.add(bar("600519.SH", t2, 10.6));
        bars.add(bar("600519.SH", t3, 10.7));
        bars.add(bar("000858.SZ", t1, 20.2));
        bars.add(bar("000858.SZ", t2, 20.4));
        bars.add(bar("000858.SZ", t3, 20.6));
        bars.add(bar("300750.SZ", t1, 45.0));
        bars.add(bar("300750.SZ", t2, 45.0));
        bars.add(bar("300750.SZ", t3, 45.0));
        minuteRepo().upsert(bars);
    }

    @Test
    void noMinutePartitionYieldsNoData() {
        seedDimension();
        Map<String, Object> out = exe().build("concept", null, 30, 5,
                null, null, null, "activity");
        assertThat(out.get("status")).isEqualTo("no_data");
        assertThat(out.get("reason")).isEqualTo("minute_missing");
    }

    @Test
    void noDimensionYieldsNoData() {
        seedMinuteAndDaily();
        Map<String, Object> out = exe().build("concept", null, 30, 5,
                null, null, null, "activity");
        assertThat(out.get("status")).isEqualTo("no_data");
        assertThat(out.get("reason")).isEqualTo("members_missing");
    }

    @Test
    void invalidParamsRejected() {
        assertThatThrownBy(() -> exe().build("bogus", null, 30, 5,
                null, null, null, "activity"))
                .isInstanceOf(BizException.class).hasMessageContaining("kind");
        assertThatThrownBy(() -> exe().build("concept", null, 30, 3,
                null, null, null, "activity"))
                .isInstanceOf(BizException.class).hasMessageContaining("分钟桶");
        assertThatThrownBy(() -> exe().build("concept", null, 30, 5,
                null, null, null, "bogus"))
                .isInstanceOf(BizException.class).hasMessageContaining("排序维度");
    }

    @Test
    void matrixBuiltWithEqualWeightAndDirtyDrop() {
        seedDimension();
        seedMinuteAndDaily();
        Map<String, Object> out = exe().build("concept", null, 30, 5,
                null, null, null, "activity");
        assertThat(out.get("status")).isEqualTo("ok");
        assertThat(out.get("basis")).isEqualTo("prev_close");
        assertThat(out.get("date")).isEqualTo(DAY.toString());
        assertThat(out.get("member_count")).isEqualTo(3);

        // sectors：300750（+50% 脏点剔除）不入榜；AI算力 pct=+0.06，白酒 +0.02
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sectors = (List<Map<String, Object>>) out.get("sectors");
        assertThat(sectors).extracting(s -> s.get("name"))
                .containsExactly("AI算力", "白酒");
        // sectors 取末桶（09:45）现涨幅：10.7/10−1 = 0.07
        assertThat(sectors.get(0).get("pct_now")).isEqualTo(0.07);
        assertThat(sectors.get(0).get("n_members_with_bars")).isEqualTo(1);
        // 涨幅归一：两板块 min-max → 100/0
        assertThat(sectors.get(0).get("score")).isEqualTo(100.0);
        assertThat(sectors.get(1).get("score")).isEqualTo(0.0);

        // timeline：leader=AI算力，rotation 首桶=0（无对照）
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> timeline = (List<Map<String, Object>>) out.get("timeline");
        assertThat(timeline).hasSize(3);
        assertThat(timeline.get(0).get("leader")).isEqualTo("AI算力");
        assertThat(timeline.get(0).get("time")).isEqualTo("09:35");
        // cross_events：板块涨幅始终 ≥0 无翻转 → 空
        assertThat((List<?>) out.get("cross_events")).isEmpty();

        // series matrix：自动榜（activity=成交额合计）展示前 10 → 2 板块
        @SuppressWarnings("unchecked")
        Map<String, Object> series = (Map<String, Object>) out.get("series");
        @SuppressWarnings("unchecked")
        List<String> seriesSectors = (List<String>) series.get("sectors");
        assertThat(seriesSectors).containsExactlyInAnyOrder("AI算力", "白酒");
        @SuppressWarnings("unchecked")
        List<List<Double>> matrix = (List<List<Double>>) series.get("matrix");
        assertThat(matrix).hasSize(2);
        assertThat(matrix.get(0)).containsExactly(0.05, 0.06, 0.07);

        // universe：300750 行情全脏点剔除 → 成员不出现（无 bars 不进 universe；
        // excluded 翻转行为由 excludeSectorsExplicitOverrideReplacesDefault 覆盖）
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> universe = (List<Map<String, Object>>) out.get("universe");
        assertThat(universe).extracting(u -> u.get("name"))
                .containsExactlyInAnyOrder("AI算力", "白酒");
    }

    @Test
    void excludeSectorsExplicitOverrideReplacesDefault() {
        seedDimension();
        seedMinuteAndDaily();
        // 300750 再补有效行情（+1%）：默认名单下 excluded=true；传空数组（关闭名称
        // 过滤）→ excluded=false（成员数不超上限即参选）
        minuteRepo().upsert(List.of(
                bar("300750.SZ", DAY.atTime(9, 35), 30.3),
                bar("300750.SZ", DAY.atTime(9, 40), 30.3)));
        Map<String, Object> withDefault = exe().build("concept", null, 30, 5,
                null, null, null, "pct");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> universeDefault =
                (List<Map<String, Object>>) withDefault.get("universe");
        Map<String, Object> rowDefault = universeDefault.stream()
                .filter(u -> "融资融券".equals(u.get("name"))).findFirst().orElseThrow();
        assertThat(rowDefault.get("excluded")).isEqualTo(true);
        Map<String, Object> override = exe().build("concept", null, 30, 5,
                null, List.of(), null, "pct");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> universeOverride =
                (List<Map<String, Object>>) override.get("universe");
        Map<String, Object> rowOverride = universeOverride.stream()
                .filter(u -> "融资融券".equals(u.get("name"))).findFirst().orElseThrow();
        assertThat(rowOverride.get("excluded")).isEqualTo(false);
    }

    @Test
    void flowColumnBlendsIntoScore() {
        seedDimension();
        seedMinuteAndDaily();
        ExtDataStore s = store();
        Map<String, Object> flowConfig = new LinkedHashMap<>();
        flowConfig.put("id", "flow1");
        flowConfig.put("mode", "snapshot");
        flowConfig.put("fields", List.of(
                Map.of("name", "symbol", "label", "代码"),
                Map.of("name", "net_flow", "label", "净流入")));
        s.writeConfig("flow1", flowConfig);
        s.writeSnapshotRows("flow1", List.of("symbol", "net_flow"), List.of(
                Map.of("symbol", "600519.SH", "net_flow", "100"),
                Map.of("symbol", "000858.SZ", "net_flow", "-50")));

        Map<String, Object> out = exe().build("concept", "flow1.net_flow", 30, 5,
                null, null, null, "flow");
        assertThat(out.get("flow_available")).isEqualTo(true);
        assertThat(out.get("flow_field")).isEqualTo("flow1.net_flow");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sectors = (List<Map<String, Object>>) out.get("sectors");
        // flow 排序：600519 净流入 100 → AI算力在前
        assertThat(sectors.get(0).get("name")).isEqualTo("AI算力");
        assertThat(sectors.get(0).get("flow")).isEqualTo(100.0);
        // 综合分 = 0.5×涨幅归一 + 0.5×资金流归一（两维都满偏 → 100）
        assertThat(sectors.get(0).get("score")).isEqualTo(100.0);
        assertThat(sectors.get(1).get("score")).isEqualTo(0.0);
    }

    @Test
    void firstCloseFallbackBasisWhenNoDaily() {
        seedDimension();
        // 无日K分区 → ref 全部退化为当日首根分钟 close → basis=first_close
        List<MinuteKlineRow> bars = new java.util.ArrayList<>();
        LocalDateTime t1 = DAY.atTime(9, 35);
        LocalDateTime t2 = DAY.atTime(9, 40);
        bars.add(bar("600519.SH", t1, 10.0));
        bars.add(bar("600519.SH", t2, 10.5));
        bars.add(bar("000858.SZ", t1, 20.0));
        bars.add(bar("000858.SZ", t2, 20.0));
        minuteRepo().upsert(bars);
        Map<String, Object> out = exe().build("concept", null, 30, 5,
                null, null, null, "activity");
        assertThat(out.get("basis")).isEqualTo("first_close");
    }

    @Test
    void crossEventsCountSignFlips() {
        seedDimension();
        dailyRepo().upsert(List.of(
                new KlineRow("600519.SH", PREV, 10, 10, 10, 10, 1.0, 1.0),
                new KlineRow("000858.SZ", PREV, 20, 20, 20, 20, 1.0, 1.0)));
        // 白酒先涨后跌：+1% → -1%（一根下穿）；AI算力恒正
        List<MinuteKlineRow> bars = new java.util.ArrayList<>();
        LocalDateTime t1 = DAY.atTime(9, 35);
        LocalDateTime t2 = DAY.atTime(9, 40);
        LocalDateTime t3 = DAY.atTime(9, 45);
        bars.add(bar("600519.SH", t1, 10.2));
        bars.add(bar("600519.SH", t2, 10.4));
        bars.add(bar("600519.SH", t3, 10.6));
        bars.add(bar("000858.SZ", t1, 20.2));
        bars.add(bar("000858.SZ", t2, 20.0));
        bars.add(bar("000858.SZ", t3, 19.8));
        minuteRepo().upsert(bars);
        Map<String, Object> out = exe().build("concept", null, 30, 5,
                null, null, null, "activity");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> events = (List<Map<String, Object>>) out.get("cross_events");
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("name")).isEqualTo("白酒");
        assertThat(events.get(0).get("dir")).isEqualTo("down");
    }
}
