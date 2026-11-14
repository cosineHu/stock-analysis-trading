package com.cosine.stock.adapter.web.workbench;

import com.cosine.stock.app.etf.EtfBoardQryExe;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ETF 看板端点（§四十一，vendor 前端 custom/etf 扩展页——ADR-0009 workbench
 * 查询面裸投影，FundController 同构）：{@code GET /api/etf/board}——
 * instruments_etf 目录 × kline_etf_enriched 最新分区的本地数据面看板
 * （零外呼；单标的实时快照走既有 /api/fund/snapshot 场内档，日K 走
 * 既有 /api/kline/daily 面路由）。响应键 snake_case（as_of/total/rows；
 * 行键 symbol/name/close/change_pct/volume/amount），无数据优雅降级
 * （as_of=null + 行情列 null，不 500）。
 */
@RestController
@RequestMapping("/api/etf")
public class EtfBoardController {

    private final EtfBoardQryExe etfBoard;

    public EtfBoardController(EtfBoardQryExe etfBoard) {
        this.etfBoard = etfBoard;
    }

    /** 看板面（目录全量 × 最新 enriched 分区投影）。 */
    @GetMapping("/board")
    public Map<String, Object> board() {
        return etfBoard.board();
    }
}
