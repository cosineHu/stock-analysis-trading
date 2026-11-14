package com.cosine.stock.app.adjustment.executor;

import com.cosine.stock.domain.market.adjustment.AdjustmentDiscrepancy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

/**
 * 双源复权因子差异的进程内近期记录（票14）。
 * 每次同步覆盖式保留最近一批（含阈值内差异——静默但可查来源）；
 * 告警同时落 audit_logs（action ADJ_DISCREPANCY），
 * M3 通知路由将消费同一事件流（本类 + audit 行）。
 */
@Component
public class AdjustmentDiscrepancyStore {

    /** 单条记录：差异 + 批次时间。 */
    public record Entry(Instant batchAt, AdjustmentDiscrepancy discrepancy) {
    }

    /** 近期批次上限（进程内观测量，非持久层）。 */
    static final int CAP = 200;

    private final CopyOnWriteArrayList<Entry> entries = new CopyOnWriteArrayList<>();

    public void record(Instant batchAt, List<AdjustmentDiscrepancy> discrepancies) {
        List<Entry> batch = new ArrayList<>(discrepancies.size());
        for (AdjustmentDiscrepancy d : discrepancies) {
            batch.add(new Entry(batchAt, d));
        }
        entries.addAll(batch);
        if (entries.size() > CAP) {
            entries.subList(0, entries.size() - CAP).clear();
        }
    }

    /** 全部近期差异（新在前）。 */
    public List<Entry> recent() {
        List<Entry> copy = new ArrayList<>(entries);
        Collections.reverse(copy);
        return copy;
    }
}
