package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.mining.MiningRunRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 挖掘锁管理三端点（上游 api/mining.py {@code /lock} 族对偶，
 * <b>受管 worker 语义下的最小诚实实现</b>）。
 *
 * <p>上游的锁是<b>跨后端实例</b>的 OS 文件锁（多个 workbench 进程抢一个
 * data_dir，锁文件记 pid，force-release 会真的 terminate 陈旧持有者进程）。
 * 本部署的挖掘由 Java 后端单进程归口（{@link MiningRunRegistry} 内存注册表 +
 * sidecar worker 由本进程启动并经取消文件协作取消），<b>不存在</b>第二个后端
 * 实例抢锁的部署形态，因此：
 * <ul>
 *   <li>{@code held} 如实映射「本进程当前有活着的挖掘 run」；{@code mine} 恒
 *       true（有 run 也必然归本进程管）；{@code holder} 只在有活 worker 时给
 *       其 pid（role=worker）。</li>
 *   <li>{@code force_releasable} 恒 false：无跨进程锁可抢，终止进程不是本面
 *       的职责——取消挖掘走 {@code POST /runs/{id}/cancel}（协作取消信号）。</li>
 *   <li>recover 幂等返回当前状态（无陈旧锁需恢复）；force-release 如实拒绝
 *       （400 + 替代路径），不伪造 {@code released:true}。</li>
 * </ul>
 *
 * <p>载荷键形状与上游 lock_status 十字键一致（前端 MiningLockStatus 类型 /
 * MiningLockControl 按 held/mine/holder/force_releasable 渲染）。
 */
@RestController
@RequestMapping("/api/backtest/mining/lock")
public class MiningLockTspController {

    /** 上游 STALE_AFTER_SECONDS 同值（本部署不参与判定，仅契约形状对齐）。 */
    private static final long STALE_AFTER_SECONDS = 600;

    private final MiningRunRegistry registry;

    public MiningLockTspController(MiningRunRegistry registry) {
        this.registry = registry;
    }

    /** GET /lock：当前锁状态（受管形态下 = 有无活 worker）。 */
    @GetMapping
    public Map<String, Object> status() {
        return lockStatus();
    }

    /** POST /lock/recover：无跨进程陈旧锁可恢复——幂等返回当前状态。 */
    @PostMapping("/recover")
    public Map<String, Object> recover() {
        return lockStatus();
    }

    /** POST /lock/force-release：终止外部进程面本部署不存在——如实拒绝。 */
    @PostMapping("/force-release")
    public Map<String, Object> forceRelease(
            @RequestBody(required = false) Map<String, Object> body) {
        throw new BizException("MINING-LOCK-501",
                "本部署的挖掘 worker 由后端进程托管，无跨进程锁可强制释放；"
                        + "需要停止挖掘请对具体任务 POST /api/backtest/mining/runs/{id}/cancel");
    }

    private Map<String, Object> lockStatus() {
        List<MiningRunRegistry.MiningRun> active = registry.activeRuns();
        MiningRunRegistry.MiningRun liveWorker = null;
        for (MiningRunRegistry.MiningRun run : active) {
            Process p = run.process();
            if (p != null && p.isAlive()) {
                liveWorker = run;
                break;
            }
        }
        boolean held = liveWorker != null;
        Map<String, Object> holder = null;
        if (liveWorker != null) {
            holder = new LinkedHashMap<>();
            holder.put("pid", liveWorker.process().pid());
            holder.put("role", "worker");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("held", held);
        out.put("mine", true);                       // 有 run 也归本进程管
        out.put("holder", holder);
        out.put("holder_source", null);
        out.put("holder_alive", held);
        out.put("pid_consistent", true);
        out.put("active_runs", active.size());
        out.put("store_idle_seconds", null);         // 无独立 store 空闲观测面
        out.put("stale_after_seconds", STALE_AFTER_SECONDS);
        out.put("force_releasable", false);
        out.put("reason", held
                ? "挖掘 worker 正在本进程监管下运行；停止请对具体任务发起取消"
                : null);
        return out;
    }
}
