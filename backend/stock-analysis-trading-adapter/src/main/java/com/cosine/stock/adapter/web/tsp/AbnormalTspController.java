package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.monitor.AbnormalViewExe;
import com.cosine.stock.client.exception.MonitorErrors;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * TSP 兼容异动监控端点族（票 M3-07，ADR-0006 原生 JSON、无 COLA 包装；
 * 语义镜像 TSP app/api/abnormal.py，port-trace 同票登记）。路径/形状保持
 * TSP 蛇形；响应形状 = vendored api.ts L853-889 消费（api-contract §2.7）：
 * <pre>
 * GET /api/abnormal/overview  → AbnormalOverview（min_closeness 默认 0.5 / limit 默认 200）
 * GET /api/abnormal/intraday  → AbnormalIntradayPayload（limit 默认 500）
 * </pre>
 * 全市场视图（非 per-user 数据——TSP 同为全局 repo 快照），登录即可读
 * （统一 Spring Security 会话链，未登录 401）。查询参数校验镜像 TSP
 * FastAPI Query ge/le（越界 → 400 MONITOR-013，TSP 422 本仓统一 400）。
 */
@RestController
@RequestMapping("/api/abnormal")
public class AbnormalTspController {

    private final AbnormalViewExe abnormalViewExe;

    public AbnormalTspController(AbnormalViewExe abnormalViewExe) {
        this.abnormalViewExe = abnormalViewExe;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview(
            @RequestParam(name = "min_closeness", defaultValue = "0.5") double minCloseness,
            @RequestParam(name = "limit", defaultValue = "200") int limit) {
        if (!Double.isFinite(minCloseness) || minCloseness < 0.0 || minCloseness > 1.0) {
            throw MonitorErrors.abnormalParamInvalid("min_closeness must be within 0..1");
        }
        if (limit < 1 || limit > AbnormalViewExe.OVERVIEW_MAX_LIMIT) {
            throw MonitorErrors.abnormalParamInvalid(
                    "limit must be within 1.." + AbnormalViewExe.OVERVIEW_MAX_LIMIT);
        }
        return abnormalViewExe.overview(minCloseness, limit);
    }

    @GetMapping("/intraday")
    public Map<String, Object> intraday(
            @RequestParam(name = "limit", defaultValue = "500") int limit) {
        if (limit < 1 || limit > AbnormalViewExe.INTRADAY_MAX_LIMIT) {
            throw MonitorErrors.abnormalParamInvalid(
                    "limit must be within 1.." + AbnormalViewExe.INTRADAY_MAX_LIMIT);
        }
        return abnormalViewExe.intraday(limit);
    }
}
