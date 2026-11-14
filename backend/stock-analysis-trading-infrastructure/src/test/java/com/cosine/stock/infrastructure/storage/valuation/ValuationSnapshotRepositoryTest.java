package com.cosine.stock.infrastructure.storage.valuation;

import com.cosine.stock.domain.market.ValuationSnapshot;
import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票 M2-08 S3：valuation_snapshots 往返——同 (thscode, trade_date) 覆盖更新、
 * per-symbol 最新（局部刷新下各标的交易日可不同）、历史序列（升序 + null 过滤）、
 * 全表最新日。null 语义保留（未披露列不补零）。
 */
@DataJdbcTest
@Import({PersistenceConfig.class, ValuationSnapshotRepository.class})
class ValuationSnapshotRepositoryTest extends AbstractPersistenceTest {

    @Autowired
    ValuationSnapshotRepository repository;

    private static final LocalDate DAY1 = LocalDate.of(2026, 9, 1);
    private static final LocalDate DAY2 = LocalDate.of(2026, 9, 2);

    @Test
    void upsertOverwritesSameSymbolAndDayAndKeepsNulls() {
        repository.upsertBatch(List.of(
                new ValuationSnapshot("600001.SH", 15.5, null, 2.5, null, null)), DAY1);
        // 同 (symbol, day) 重拉覆盖：值更新、null 覆盖
        repository.upsertBatch(List.of(
                new ValuationSnapshot("600001.SH", 16.0, null, 2.6, 1.8, null)), DAY1);

        Map<String, ValuationSnapshotRepository.ValuationRow> latest = repository.latestPerSymbol();
        ValuationSnapshot row = latest.get("600001.SH").snapshot();
        assertThat(latest).hasSize(1);
        assertThat(row.peTtm()).isEqualTo(16.0);
        assertThat(row.pbMrq()).isEqualTo(2.6);
        assertThat(row.psTtm()).isEqualTo(1.8);
        assertThat(row.peMrq()).isNull();   // 未披露语义往返保留
        assertThat(latest.get("600001.SH").tradeDate()).isEqualTo(DAY1);
    }

    @Test
    void latestPerSymbolPicksNewestDayPerSymbolIndependently() {
        repository.upsertBatch(List.of(
                new ValuationSnapshot("600001.SH", 15.5, null, null, null, null)), DAY1);
        repository.upsertBatch(List.of(
                new ValuationSnapshot("600001.SH", 16.0, null, null, null, null),
                new ValuationSnapshot("000001.SZ", 8.0, null, null, null, null)), DAY2);

        Map<String, ValuationSnapshotRepository.ValuationRow> latest = repository.latestPerSymbol();
        // 局部刷新：600001 最新为 DAY2，000001 只有 DAY2 一行
        assertThat(latest.get("600001.SH").snapshot().peTtm()).isEqualTo(16.0);
        assertThat(latest.get("600001.SH").tradeDate()).isEqualTo(DAY2);
        assertThat(latest.get("000001.SZ").snapshot().peTtm()).isEqualTo(8.0);
        assertThat(latest.get("000001.SZ").tradeDate()).isEqualTo(DAY2);
    }

    @Test
    void historyReturnsAscendingNonNullObservationsCapped() {
        repository.upsertBatch(List.of(new ValuationSnapshot("600001.SH",
                10.0, null, null, null, null)), DAY1.minusDays(2));
        repository.upsertBatch(List.of(new ValuationSnapshot("600001.SH",
                12.0, null, null, null, null)), DAY1.minusDays(1));
        repository.upsertBatch(List.of(new ValuationSnapshot("600001.SH",
                null, null, null, null, null)), DAY1);   // 全 null 行不入历史
        repository.upsertBatch(List.of(new ValuationSnapshot("000001.SZ",
                99.0, null, null, null, null)), DAY1);   // 他标的不串

        List<Double> all = repository.history("600001.SH", "pe_ttm", 250);
        assertThat(all).containsExactly(10.0, 12.0);   // 升序、null 过滤、他标的不串

        assertThat(repository.history("600001.SH", "pe_ttm", 1)).containsExactly(12.0);
        // 列名白名单 fail-closed：白名单外列名抛出（与 ValuationView.raw 同语义）
        Assertions.assertThatThrownBy(
                () -> repository.history("600001.SH", "no_such_column", 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void historyAcceptsExactlyTheFiveValuationBaseColumns() {
        // 白名单与数据列一一对应的对齐断言（列名多处定义，漂移在此兜底）
        for (String column : List.of("pe_ttm", "pe_mrq", "pb_mrq", "ps_ttm", "pcf_ttm")) {
            assertThat(repository.history("600001.SH", column, 10)).isEmpty();
        }
        assertThatThrownBy(() -> repository.history("600001.SH", "close", 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void latestDateReflectsMaxAcrossTable() {
        assertThat(repository.latestDate()).isEmpty();   // 本类隔离前先验证空语义（同库其他测试可能先行——空断言仅在本表无 DAY2 数据时成立）

        repository.upsertBatch(List.of(
                new ValuationSnapshot("600001.SH", 1.0, null, null, null, null)), DAY1);
        repository.upsertBatch(List.of(
                new ValuationSnapshot("000001.SZ", 2.0, null, null, null, null)), DAY2);

        assertThat(repository.latestDate()).contains(DAY2);
    }
}
