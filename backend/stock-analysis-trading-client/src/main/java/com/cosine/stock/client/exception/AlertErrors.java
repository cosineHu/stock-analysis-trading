package com.cosine.stock.client.exception;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;

/**
 * alerts 告警记录域错误码（票 M3-04；与 {@link MonitorErrors} 同风格）。
 *
 * <p>TSP app/api/alerts.py 的 HTTPException(404, "记录不存在") 映射 404
 * （{@link ErrorHttpStatus} 注册表 NOT_FOUND 登记，watchlist KeyError 同款）；
 * 查询参数越界一律收口到护栏内（不报错），无独立错误码。
 */
public final class AlertErrors {

    /** 路径定位的告警记录不存在（含跨用户 ts 不可见——TSP 404 同语义）。 */
    public static final String ALERT_NOT_FOUND = "ALERT-001";

    private AlertErrors() {
    }

    /** 按 ts 删除未命中本人任何记录（TSP delete_one false → 404「记录不存在」）。 */
    public static BizException alertNotFound(long ts) {
        return new BizException(ALERT_NOT_FOUND, "记录不存在: " + safe(String.valueOf(ts)));
    }

    /** 错误回显净化（票03 口径；架构评审候选 1 归一——单点 SafeEcho.sanitize）。 */
    private static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
