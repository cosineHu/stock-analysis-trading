package com.cosine.stock.app.dump.executor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * dump 导入进度（票13 AC5：进度与失败明细可查）。
 * 写侧仅导入线程（单线程 executor 串行化），读侧为 HTTP 轮询——
 * 以 synchronized 快照保证可见性。IDLE=从未触发。
 */
public final class DumpImportProgress {

    public enum Status { IDLE, RUNNING, SUCCESS, FAILED }

    /** 单条失败明细：哪个 dump、错在哪、何时。 */
    public record Failure(String dump, String error, Instant at) {
    }

    private Status status = Status.IDLE;
    private String dumpType;
    private String dumpKey;
    private boolean skipped;
    private long rowsProcessed;
    private Instant startedAt;
    private Instant finishedAt;
    private final List<Failure> failures = new ArrayList<>();

    public synchronized void start(String dumpType, String dumpKey) {
        this.status = Status.RUNNING;
        this.dumpType = dumpType;
        this.dumpKey = dumpKey;
        this.skipped = false;
        this.rowsProcessed = 0;
        this.startedAt = Instant.now();
        this.finishedAt = null;
        this.failures.clear();
    }

    public synchronized void addRows(long rows) {
        this.rowsProcessed += rows;
    }

    public synchronized void succeedSkipped() {
        this.skipped = true;
        finish(Status.SUCCESS);
    }

    public synchronized void succeed() {
        finish(Status.SUCCESS);
    }

    public synchronized void fail(String dump, String error) {
        this.failures.add(new Failure(dump, error, Instant.now()));
        finish(Status.FAILED);
    }

    private void finish(Status finalStatus) {
        this.status = finalStatus;
        this.finishedAt = Instant.now();
    }

    public synchronized boolean isRunning() {
        return status == Status.RUNNING;
    }

    /** 可观测快照（GET /api/data/dump/progress 的载荷）。 */
    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status.name());
        out.put("dump_type", dumpType);
        out.put("dump_key", dumpKey);
        out.put("skipped", skipped);
        out.put("rows_processed", rowsProcessed);
        out.put("started_at", startedAt == null ? null : startedAt.toString());
        out.put("finished_at", finishedAt == null ? null : finishedAt.toString());
        List<Map<String, Object>> failureList = new ArrayList<>();
        for (Failure f : failures) {
            failureList.add(new LinkedHashMap<>(Map.of(
                    "dump", f.dump() == null ? "" : f.dump(),
                    "error", f.error() == null ? "" : f.error(),
                    "at", f.at().toString())));
        }
        out.put("failures", failureList);
        return out;
    }
}
