package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.market.LadderDayRow;
import com.cosine.stock.domain.market.LimitBreakPoolEntry;
import com.cosine.stock.domain.market.LimitUpPoolEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M3-02 normalizer 归一矩阵（S2 fixtures 的纯解析侧）：thscode canonical
 * （大写化/畸形行跳过不中止整批）、null = 未披露原样保留不补零、数值容忍
 * number 与数值字符串两种线格式（M2-08 同源实测）。fixture 即契约快照的可执行形态。
 */
class FuyaoLadderNormalizerTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Path FIXTURES = Path.of("src/test/resources/fuyao");

    JsonNode fixture(String name) throws Exception {
        return JSON.readTree(Files.readString(FIXTURES.resolve(name))).path("data");
    }

    // ---------------- 涨停池 ----------------

    @Test
    void limitUpPoolCanonicalizesSkipsMalformedAndPreservesNulls() throws Exception {
        List<LimitUpPoolEntry> rows = new FuyaoLimitUpPoolNormalizer()
                .normalize(fixture("limit-up-pool-ok.json"));

        // 畸形 thscode 行跳过（不中止整批），小写后缀 canonical 为 .SZ
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).thscode()).isEqualTo("600001.SH");
        assertThat(rows.get(1).thscode()).isEqualTo("000001.SZ");

        // 官方封单口径字段全量映射
        assertThat(rows.get(0).sealMoney()).isEqualTo(5.2e7);
        assertThat(rows.get(0).continueDayCnt()).isEqualTo(3);
        assertThat(rows.get(0).limitUpReason()).isEqualTo("业绩增长+题材热度");
        assertThat(rows.get(0).isSt()).isFalse();
        assertThat(rows.get(0).isNew()).isFalse();

        // null 保留不补零 + 数值字符串容忍（seal_money="8800000.5"）
        assertThat(rows.get(1).continueDayCnt()).isNull();
        assertThat(rows.get(1).maxSealMoney()).isNull();
        assertThat(rows.get(1).limitUpReason()).isNull();
        assertThat(rows.get(1).sealMoney()).isEqualTo(8800000.5);
        assertThat(rows.get(1).isNew()).isTrue();
    }

    @Test
    void limitUpPoolToleratesNonObjectAndMissingItem() {
        assertThat(new FuyaoLimitUpPoolNormalizer().normalize(null)).isEmpty();
        assertThat(new FuyaoLimitUpPoolNormalizer()
                .normalize(JSON.createObjectNode())).isEmpty();
    }

    // ---------------- 炸板池 ----------------

    @Test
    void limitBreakPoolMapsOpenTimesAndPreservesNullTurnover() throws Exception {
        List<LimitBreakPoolEntry> rows = new FuyaoLimitBreakPoolNormalizer()
                .normalize(fixture("limit-break-pool-ok.json"));
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).thscode()).isEqualTo("600003.SH");
        assertThat(rows.get(0).openTimes()).isEqualTo(2);       // 开板次数，非连板天数
        assertThat(rows.get(0).turnover()).isNull();
        assertThat(rows.get(0).changePct()).isEqualTo(7.05);
    }

    // ---------------- 连板天梯 ----------------

    @Test
    void ladderKeepsEmptyTiersAndNullSealNextday() throws Exception {
        List<LadderDayRow> days = new FuyaoLadderNormalizer()
                .normalize(fixture("limit-up-ladder-ok.json"));
        assertThat(days).hasSize(2);
        assertThat(days.get(0).date()).isEqualTo("2026-09-04");
        // 缺梯队 = 空列表（契约正常行为，不是数据错误）
        assertThat(days.get(0).threeBoard()).isEmpty();
        assertThat(days.get(0).twoBoard().get(0).sealNextday()).isEqualTo("续板");
        // 最近交易日 seal_nextday=null 原样保留；畸形 thscode 成员被跳过
        assertThat(days.get(1).threeBoard()).hasSize(1);
        assertThat(days.get(1).threeBoard().get(0).boardNum()).isEqualTo(3);
        assertThat(days.get(1).threeBoard().get(0).sealNextday()).isNull();
        assertThat(days.get(1).sevenOver()).isEmpty();
        // allStocks 拼接（梯队降序）
        assertThat(days.get(0).allStocks()).hasSize(1);
    }

    // ---------------- 竞价快照 ----------------

    @Test
    void auctionMapsFieldsAndPreservesNulls() throws Exception {
        List<AuctionQuote> rows = new FuyaoAuctionNormalizer()
                .normalize(fixture("auction-final-ok.json"));
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).thscode()).isEqualTo("600001.SH");
        assertThat(rows.get(0).auctionPrice()).isEqualTo(14.64);
        assertThat(rows.get(0).preClosePrice()).isEqualTo(13.31);
        assertThat(rows.get(0).floatMarketCap()).isEqualTo(1.2e10);
        // 未就绪字段 null 原样（禁止零值/模拟行情补齐）
        assertThat(rows.get(1).auctionVolume()).isNull();
        assertThat(rows.get(1).auctionAmount()).isNull();
        assertThat(rows.get(1).floatMarketCap()).isNull();
    }

    @Test
    void auctionNotReadyItemNullYieldsEmpty() {
        assertThat(new FuyaoAuctionNormalizer().normalize(null)).isEmpty();
    }
}
