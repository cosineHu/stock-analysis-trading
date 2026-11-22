package com.cosine.stock.infrastructure.provider.tencent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// M74 隔夜外盘解析锁（实测 2026-11-22 端点契约快照）：GBK `~` 分隔字段序
// （1=名/2=代码/3=最新/4=昨收/30=时间/32=涨跌幅）、畸形行跳过、空 → null。

class TencentClientParseTest {

    private static final String FIXTURE = """
            v_usDJI="200~道琼斯~.DJI~48147.33~49097.06~49071.82~1167163269~0~0~47921.18~0~0~0~0~0~0~0~0~0~48576.70~0~0~0~0~0~0~0~0~0~~2026-11-20 16:35:59~-949.73~-1.93~49594.90~47998.86~USD~~~";
            v_usIXIC="200~纳斯达克~.IXIC~22617.73~23879.20~23592.67~10597030699~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~~2026-11-20 17:15:59~-1261.47~-5.28~23837.76~22513.01~USD~~~";
            v_pv_none="200~空行情~.XXX~~~~~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~~0~0~0~0~~~";
            """;

    @Test
    void parseOverseasContract() {
        List<TencentClient.OverseasIndex> rows = TencentClient.parseOverseas(FIXTURE);
        assertEquals(2, rows.size()); // 空行情行跳过
        TencentClient.OverseasIndex dji = rows.get(0);
        assertEquals(".DJI", dji.code());
        assertEquals("道琼斯", dji.name());
        assertEquals(48147.33, dji.price());
        assertEquals(49097.06, dji.prevClose());
        assertEquals(-1.93, dji.changePct());
        assertEquals("2026-11-20 16:35:59", dji.quotedAt());
        TencentClient.OverseasIndex ixic = rows.get(1);
        assertEquals(-5.28, ixic.changePct());
    }

    @Test
    void parseEmptyBodyReturnsNull() {
        assertNull(TencentClient.parseOverseas(""));
        assertNull(TencentClient.parseOverseas("v_none=\"\";"));
    }

    @Test
    void codesFixtureCoversThreeMajorIndices() {
        assertTrue(TencentClient.OVERSEAS_CODES.containsAll(List.of("usDJI", "usIXIC", "usINX")));
    }
}
