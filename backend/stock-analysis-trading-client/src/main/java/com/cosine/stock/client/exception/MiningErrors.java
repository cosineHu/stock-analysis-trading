package com.cosine.stock.client.exception;

/**
 * mining 挖掘域错误码（票 M4.5-03；与 {@link BacktestErrors} 同风格）。
 *
 * <p>HTTP 映射（状态归属见 {@link ErrorHttpStatus} 注册表）：PARAM/DATA/SIGNATURE/STATE 类 → 400
 * （缺省分支）；QUOTA_EXCEEDED → <b>429</b>（per-user 日配额/并发上限触达，
 * detail 约定——TSP FastAPI HTTPException 形状 {detail}）；RUN_NOT_FOUND →
 * <b>404</b>（授权谓词：跨用户/不存在 run 同 404，不泄露存在性，票04 承载）。
 */
public final class MiningErrors {

    /** 挖掘请求参数非法（factor_names 空/超 48、未知 budget_profile、asset_type 非法、source 非法等）。 */
    public static final String PARAM_INVALID = "MINING-001";
    /** 同参签名去重命中：同 user + signature 的未终态 run 已存在（除非 force 重跑）。 */
    public static final String SIGNATURE_ACTIVE = "MINING-DUP";
    /** 配额触达：日配额（quota.mining.daily）用尽或单用户并发挖掘超上限（429）。 */
    public static final String QUOTA_EXCEEDED = "MINING-QUOTA";
    /** 数据面未就绪：enriched generation marker 缺失/损坏，无法固化 data_fingerprint。 */
    public static final String DATA_UNAVAILABLE = "MINING-DATA";
    /** run 状态非法：对终态 run 取消等状态机违规操作（400）。 */
    public static final String RUN_STATE_INVALID = "MINING-STATE";
    /** 发布达标门不过（票 M4.5-05：TSP mining_candidates.py 409 同语义，reasons 随消息）。 */
    public static final String GATE_NOT_QUALIFIED = "MINING-GATE";
    /** run 不存在或非当前用户（隔离谓词——跨用户同 404，不泄露存在性）。 */
    public static final String RUN_NOT_FOUND = "MINING-NF";

    private MiningErrors() {
    }
}
