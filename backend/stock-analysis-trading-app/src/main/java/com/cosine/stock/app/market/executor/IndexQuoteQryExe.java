package com.cosine.stock.app.market.executor;

import com.cosine.stock.app.common.TtlMemo;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 指数行情查询（GET /api/intraday/indices + 看板 indices 段共用，dashboard 票02 后续）。
 * 数据面 = kline_index_daily parquet 最近两日收盘（last/prev→涨跌幅，百分数口径，
 * 与上游 kline_index_daily SQL 口径一致）；名称解析顺序：指数专名（CORE_INDEX_NAMES 镜像
 * upstream index_const）→ instruments 名称面 → symbol 兜底。本地无指数
 * 日K 分区时各价格字段如实 null（未披露不补零）。30s TTL 缓存（前端 10-15s 轮询）。
 */
@Component
public class IndexQuoteQryExe {

    private static final Logger log = LoggerFactory.getLogger(IndexQuoteQryExe.class);

    /** 核心指数清单单一权威（镜像 upstream app/services/index_const.py）。 */
    public static final Map<String, String> CORE_INDEX_NAMES;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("000001.SH", "上证指数");
        m.put("399001.SZ", "深证成指");
        m.put("399006.SZ", "创业板指");
        m.put("000680.SH", "科创综指");
        CORE_INDEX_NAMES = Collections.unmodifiableMap(m);
    }

    private final ParquetKlineRepository indexKline;
    private final ParquetInstrumentsRepository instruments;
    private final TtlMemo.Keyed<String, List<Map<String, Object>>> memoBySymbolKey;

    public IndexQuoteQryExe(
            @Qualifier("parquetIndexKlineRepository")
            ParquetKlineRepository indexKline,
            ParquetInstrumentsRepository instruments,
            Clock clock) {
        // 指数行情读 kline_index_daily 面（@Primary 个股面之外的第二 bean，qualifier 消歧）
        this.indexKline = indexKline;
        this.instruments = instruments;
        this.memoBySymbolKey = new TtlMemo.Keyed<>(30_000, clock, 64);
    }

    /**
     * 指定符号的指数行情行（保持入参顺序）。无 kline 数据的符号照常输出行，
     * 价格字段 null——前端卡片显示空值而非报错。symbols null/空 → 核心四只
     * （{@link #CORE_INDEX_NAMES}，IntradayTspController 看板同口径）——此前
     * null 直落 String.join NPE（AI 助手 get_indices 无参调用实证，补记·四十二）。
     */
    public List<Map<String, Object>> quotes(List<String> symbols) {
        List<String> effective = symbols == null || symbols.isEmpty()
                ? List.copyOf(CORE_INDEX_NAMES.keySet())
                : symbols;
        String key = String.join(",", effective);
        return memoBySymbolKey.get(key, k -> build(effective));
    }

    /** 强失效缓存（POST /api/data/refresh-cache 消费；下次 get 全量重建）。 */
    public void invalidate() {
        memoBySymbolKey.clear();
    }

    private List<Map<String, Object>> build(List<String> symbols) {
        List<Map<String, Object>> out = new ArrayList<>(symbols.size());
        for (String symbol : symbols) {
            List<KlineRow> bars;
            try {
                bars = indexKline.readDaily(symbol, 2);
            } catch (RuntimeException e) {
                // 单符号读失败（Parquet 分区损坏 / Windows winutils 权限抖动等）不拖垮
                // 整批——降级为 null 价格行（与「无数据」同语义，本类 javadoc 口径），
                // 看板卡片显示空值而非 500 穿透；log 留痕不吞数据面问题。
                log.warn("index kline read failed, degrade to null row: {} ({})",
                        symbol, e.getMessage());
                bars = List.of();
            }
            Double last = bars.size() >= 1 ? bars.get(bars.size() - 1).close() : null;
            Double prev = bars.size() >= 2 ? bars.get(bars.size() - 2).close() : null;
            Double changeAmount = last != null && prev != null && prev != 0 ? last - prev : null;
            Double changePct = last != null && prev != null && prev != 0 ? (last - prev) / prev * 100 : null;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("symbol", symbol);
            row.put("name", nameOf(symbol));
            row.put("last_price", last);
            row.put("close", last);
            row.put("prev_close", prev);
            row.put("change_pct", changePct);
            row.put("change_amount", changeAmount);
            out.add(row);
        }
        return out;
    }

    /** 名称解析：核心指数专名 → instruments 名称面 → symbol 兜底。 */
    /** 公开名称解析面（指数日K端点复用）：专名 → instruments 目录 → symbol 兜底。 */
    public String displayName(String symbol) {
        return nameOf(symbol);
    }

    String nameOf(String symbol) {
        String core = CORE_INDEX_NAMES.get(symbol);
        if (core != null) {
            return core;
        }
        return instruments.namesBySymbol(List.of(symbol)).get(symbol);
    }
}
