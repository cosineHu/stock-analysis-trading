package com.cosine.stock.infrastructure.provider.eastmoney;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

// M82 股指期货契约解析锁（实测 2026-11-22 端点契约快照）：push2 get fltt=2
// 浮点价字段序、kline CSV 序、data:null → null（不补零不臆造，ADR-0003）。

class EastmoneyFuturesParseTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** IF 主力 8.040130 实测响应形态（fltt=2 浮点价；f60=昨结算语义）。 */
    private static final String QUOTE_FIXTURE = """
            {"rc":0,"rt":4,"data":{"f43":3869.0,"f44":3889.8,"f45":3836.0,"f46":3889.8,
            "f47":103707,"f48":120077599260.0,"f57":"040130","f58":"IF主力合约",
            "f60":3925.8,"f170":-1.20,"f86":1795160371}}""";

    private static final String KLINE_FIXTURE = """
            {"rc":0,"data":{"code":"040130","name":"IF主力合约","klines":[
            "2026-11-20,3898.0,3925.8,3945.2,3890.0,98210,1155330000000.00",
            "2026-11-21,3898.0,3869.0,3889.8,3836.0,103707,1200775992600.00"]}}""";

    @Test
    void parseQuoteContract() throws Exception {
        EastmoneyClient.FuturesQuote q =
                EastmoneyClient.parseFuturesQuote(JSON.readTree(QUOTE_FIXTURE));
        assertEquals("040130", q.code());
        assertEquals("IF主力合约", q.name());
        assertEquals(3869.0, q.price());
        assertEquals(3889.8, q.open());
        assertEquals(3836.0, q.low());
        assertEquals(3925.8, q.prevSettle());
        assertEquals(-1.20, q.changePct());
        assertEquals(103707.0, q.volume());
        assertEquals(1795160371L, q.quotedAt());
    }

    @Test
    void parseQuoteNullDataFailsClosed() throws Exception {
        // clist 探错时实测形态：rc:100 + data:null → null（不造数）
        assertNull(EastmoneyClient.parseFuturesQuote(
                JSON.readTree("{\"rc\":100,\"data\":null}")));
        assertNull(EastmoneyClient.parseFuturesQuote(
                JSON.readTree("{\"data\":{\"f43\":null}}")));
    }

    @Test
    void parseIndexRealtimeContract() throws Exception {
        EastmoneyClient.IndexRealtime r = EastmoneyClient.parseIndexRealtime(
                JSON.readTree("{\"data\":{\"f43\":3954.57,\"f57\":\"000300\",\"f60\":3984.84,\"f170\":-0.76,\"f86\":1795162299}}"));
        assertEquals("000300", r.code());
        assertEquals(3954.57, r.price());
        assertEquals(-0.76, r.changePct());
    }

    @Test
    void parseDailyContract() throws Exception {
        List<EastmoneyClient.FuturesDay> rows =
                EastmoneyClient.parseFuturesDaily(JSON.readTree(KLINE_FIXTURE));
        assertEquals(2, rows.size());
        EastmoneyClient.FuturesDay last = rows.get(1);
        assertEquals("2026-11-21", last.date());
        assertEquals(3869.0, last.close());
        assertEquals(103707.0, last.volume());
        assertEquals(1200775992600.00, last.amount());
    }

    @Test
    void parseDailyEmptyKlinesFailsClosed() throws Exception {
        assertNull(EastmoneyClient.parseFuturesDaily(
                JSON.readTree("{\"data\":{\"klines\":[]}}")));
    }
}
