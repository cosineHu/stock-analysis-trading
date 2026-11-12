package com.cosine.stock.client.exception;

/**
 * 模拟盘（Paper Trading）域错误码（.scratch/paper/spec.md 票01；与
 * {@link GuardianErrors} 同风格）。
 *
 * <p>HTTP 映射（状态归属见 {@link ErrorHttpStatus} 注册表）：PARAM_INVALID /
 * STATE_CONFLICT 不登记 → 400 缺省分支（上游 api/paper.py 对账户冻结/撤单
 * miss/参数非法统一 400，逐条对齐）；ACCOUNT_NOT_FOUND / RULE_NOT_FOUND →
 * <b>404</b>（按 id 定位空集——上游 api/paper.py delete_account/auto_rules
 * miss 的 404 同语义）；EXEC_CONFLICT → <b>409</b>（执行通道域冲突，上游
 * ValueError→409 同语义）；EXEC_UNAVAILABLE → <b>503</b>（执行器未就绪，
 * 上游 lifespan 503 同语义）。
 */
public final class PaperErrors {

    /** 请求参数/状态非法（账户 id 形态、qty 非 100 倍数、qty/amount 双给或双缺、费用越界、撤单 miss 等）。 */
    public static final String PARAM_INVALID = "PAPER-001";
    /** 账户不存在（DELETE /account 按 ?account= 定位空集）。 */
    public static final String ACCOUNT_NOT_FOUND = "PAPER-NF";
    /** 自动规则不存在（enabled/delete 按 id 定位空集）。 */
    public static final String RULE_NOT_FOUND = "PAPER-NF-RULE";
    /** 冻结账户拒单（上游同 400，不登记 409——HTTP 语义对齐上游 api/paper.py）。 */
    public static final String STATE_CONFLICT = "PAPER-CONFLICT";
    /**
     * 执行通道域冲突（绑定前置不过/stale revision/状态损坏/参数拒绝——上游
     * ValueError → 409 同语义；spec .scratch/paper-exec/ 关键决定 11）。
     */
    public static final String EXEC_CONFLICT = "PAPER-EXEC-409";
    /** 执行通道执行器未运行（调度器未启动/多实例租约外——上游 lifespan 503 同语义）。 */
    public static final String EXEC_UNAVAILABLE = "PAPER-EXEC-503";

    private PaperErrors() {
    }
}
