package com.cosine.stock.client.exception;

/**
 * 策略守护（Guardian）域错误码（.scratch/guardian/spec.md 票02；与
 * {@link MiningErrors} 同风格）。
 *
 * <p>HTTP 映射（状态归属见 {@link ErrorHttpStatus} 注册表）：PARAM/STATE 类 →
 * 400 缺省分支；ACTIVE_RUN_EXISTS → <b>409</b>（全局单飞——上游
 * api/guardian.py:322-324「已有守护复验任务在运行」同语义，前端按钮禁用
 * 依赖此契约）；RUN_NOT_FOUND → <b>404</b>（授权谓词：跨用户/不存在 run 同
 * 404，不泄露存在性）；OBJECTIVE_UNSUPPORTED → 400（本部署 objective 白名单
 * 外——spec 关键决定 3，诚实拒绝不造数）。
 */
public final class GuardianErrors {

    /** 守护请求参数非法（objective 白名单外、limit 越界、strategy id 形态非法等）。 */
    public static final String PARAM_INVALID = "GUARDIAN-001";
    /** 全局单飞：存在 ACTIVE（queued/running/cancelling）守护 run，拒绝并发复验。 */
    public static final String ACTIVE_RUN_EXISTS = "GUARDIAN-ACTIVE";
    /** run 不存在或非当前用户（隔离谓词——跨用户同 404，不泄露存在性）。 */
    public static final String RUN_NOT_FOUND = "GUARDIAN-NF";
    /** 档案不存在（drop/rerun 定位空集）。 */
    public static final String PROFILE_NOT_FOUND = "GUARDIAN-PF";
    /** objective 白名单外（本部署回测 stats 不产该指标，spec 关键决定 3）。 */
    public static final String OBJECTIVE_UNSUPPORTED = "GUARDIAN-OBJ";

    private GuardianErrors() {
    }
}
