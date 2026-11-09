package com.cosine.stock.client.exception;

/**
 * backtest 回测域错误码（票 M4-03；与 {@link MonitorErrors} 同风格）。
 *
 * <p>HTTP 映射（状态归属见 {@link ErrorHttpStatus} 注册表）：PARAM 类 → 400（缺省分支）；
 * QUOTA_EXCEEDED → <b>429</b>（per-user 日配额/并发上限触达，连接前 4xx 预检
 * detail 约定——TSP FastAPI HTTPException 形状 {detail}）。
 */
public final class BacktestErrors {

    /** 回测请求参数非法（坏 JSON/坏日期/未知枚举/分钟级不支持等，stream 连接前 400 预检）。 */
    public static final String PARAM_INVALID = "BACKTEST-001";
    /** 配额触达：日配额（quota.backtest.daily）用尽或单用户并发回测超上限（429）。 */
    public static final String QUOTA_EXCEEDED = "BACKTEST-QUOTA";
    /** 回测版本记录不存在（/strategy/runs/{run_id}/evidence 占位面，404）。 */
    public static final String RUN_NOT_FOUND = "BACKTEST-404";

    private BacktestErrors() {
    }
}
