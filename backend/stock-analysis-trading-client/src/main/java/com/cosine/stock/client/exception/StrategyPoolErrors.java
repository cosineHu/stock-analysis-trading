package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * 策略池域错误码（TSP v0.3.35 strategy_pool 回移）。
 *
 * <p>上游错误面：ValueError → 400（校验/乐观锁/归档禁入池）、KeyError → 404
 * （池外移除/档案库外恢复/无记录/分组不存在）。池是界面状态，写操作不做策略
 * 引擎存在性校验（前端按策略列表 prune 失效 ID，v1 行为一致）。
 */
public final class StrategyPoolErrors {

    public static final String INVALID = "STRATEGY-POOL-001";
    public static final String NOT_FOUND = "STRATEGY-POOL-404";

    private StrategyPoolErrors() {
    }

    /** 校验类拒绝（上游 ValueError → 400）。 */
    public static BizException invalid(String message) {
        return new BizException(INVALID, message);
    }

    /** 定位类不存在（上游 KeyError → 404）：池外移除/档案库外恢复/无库级记录/分组不存在。 */
    public static BizException notFound(String message) {
        return new BizException(NOT_FOUND, message);
    }
}
