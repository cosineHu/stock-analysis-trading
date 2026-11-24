package com.cosine.stock.app.market.executor;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M137：展示面板块前缀与注册制段位对齐锁。
 *
 * <p>背景：上游 matrix.py 板块前缀扩容（创业板 +302、科创板 +689），回测侧
 * {@code PriceLimits.GEM_PREFIXES}={300,301,302} 已同口径；总览展示面
 * {@code boardOf} 仍停在 300/301 → 302 段新上市公司在分布/板块聚合里被计成
 * 「深主板」。本测试锁定五板块判定 + 新段位。
 */
class OverviewQryExeBoardOfTest {

    @Test
    void gemIncludesNew302Segment() {
        assertThat(OverviewQryExe.boardOf("302132.SZ")).isEqualTo("创业板");
        assertThat(OverviewQryExe.boardOf("300750.SZ")).isEqualTo("创业板");
        assertThat(OverviewQryExe.boardOf("301269.SZ")).isEqualTo("创业板");
    }

    @Test
    void starIncludes689Segment() {
        assertThat(OverviewQryExe.boardOf("689009.SH")).isEqualTo("科创板");
        assertThat(OverviewQryExe.boardOf("688981.SH")).isEqualTo("科创板");
    }

    @Test
    void legacyBoardsUnchanged() {
        assertThat(OverviewQryExe.boardOf("430047.BJ")).isEqualTo("北交所");
        assertThat(OverviewQryExe.boardOf("600519.SH")).isEqualTo("沪主板");
        assertThat(OverviewQryExe.boardOf("000001.SZ")).isEqualTo("深主板");
        assertThat(OverviewQryExe.boardOf("832000.BJ")).isEqualTo("北交所");
        assertThat(OverviewQryExe.boardOf("")).isEqualTo("其他");
    }
}
